#!/usr/bin/env python3
"""Install and walk FireMUD's ordinary first walk in its own Kind cluster. See README.md."""

import argparse
import json
import re
import subprocess
import sys
import time
from contextlib import nullcontext
from pathlib import Path

import first_walk_backup as backups
import first_walk_content as world_content
import first_walk_coordination as coordination
import first_walk_layout as layout
import first_walk_manifests as manifests
import first_walk_migration as migration
import first_walk_operators as owners
import first_walk_terms as creator_terms
import first_walk_update as updates
from first_walk_attestor import require_no_fixture_owner, serve_initial_account
from first_walk_clock import clear_clock_hold, wait_for_clock
from first_walk_cluster import (
    FirstWalkCluster,
    _container,
    create_kind_cluster,
    delete_own_cluster,
    require_no_kind_cluster,
    require_owner_uid,
    start_own_node,
    wait_until,
)
from first_walk_keys import InstallKeys, lifecycle_objects
from first_walk_open import keep_open, serve, still_starting
from first_walk_proof import TELNET_PORT, WEBSOCKET_PORT, join_world, walking_proof
from first_walk_public import PROXY_PORT, PublicAddress, require_origin
from first_walk_registration import Registration, observe, processes
from first_walk_release import DRIVER, read_release, recorded_service_release_identity
from first_walk_signer import SignerLifecycle, trust_config
from first_walk_state import Journal, OutcomeUnknown, install_lock, private_folder, require_maintenance_publication_idle
from first_walk_wire import decode_initial_draft_receipt, digest, launch_request, successor_request, target_descriptor
from kind_coordination_tls import REDIS_IMAGE
from kind_native_backing import require, run
from kind_smoke_images import install_smoke_image
from run_installed_smoke import local_backing_image, pinned_postgres_source, runtime_image_tag

_REPOSITORY = "docker.io/library/firemud-playable-dev"
_SOURCE_LABEL = "net.firedevops.firemud.play.source"  # Checked against the clean checkout before import.
# Account's sign-in limit script accepts exactly this Redis version. Coordination keeps its own.
_CACHE_IMAGE = "redis:8.10-alpine@sha256:7958cfbb9d152f87dadfbc89f1b0b15938f0b81ff8982feb327476f4911935c3"
_AUTHORING = (layout.ACCOUNT, layout.GAME_DESIGN)
_TARGET_OWNERS = (layout.WORLD, layout.ENTITY, layout.AUTOMATION, layout.GAME_LOGIC)
# Words that a command could read as somebody other than one named character. Account refuses the same ones.
_RESERVED_NAMES = {"all", "everyone", "here", "me", "nobody", "self", "someone", "you"}
_HOLD_SECONDS = 35  # Account's 30-second hold plus the two clocks' difference.
STEPS = (
    "keys", "terms", "characters", "content", "cluster", "images", "manifests", "backing", "migration", "databases", "coordination",
    "account-and-design", "signer", "creator", "creator-terms", "players", "tenant", "draft", "target", "owners",
    "deliver", "commit", "publish",
    "game-session", "register", "launch", "issuer", "ingress", "browser", "join", "assignment", "walk",
)
# A started step of these cannot just be repeated. Its own recovery decides, or the tool stops.
_ONCE = {"keys", "cluster", "migration", "databases"}
# Exit codes of `update`, besides 0 for updated or already current and 1 for stopped before any change.
NEEDS_NEW_WORLD, PUT_BACK, UPDATE_NEEDS_A_PERSON = 10, 20, 30
NEEDS_RESTORE = 40  # Of any command: starting it again can't help.
_LOCAL = {"keys", "terms", "characters", "content", "cluster"}  # These run before there is a cluster to bind to.


class FirstWalkInstall:
    def __init__(self, folder, options, *, runner=run, sleep=time.sleep, out=print):
        self.folder, self.options, self.runner, self._sleep, self.out = folder, options, runner, sleep, out
        self.journal = Journal(folder)
        self.allow_publication = lambda: None
        self.keys = InstallKeys(folder)
        self.address = PublicAddress(folder)
        self.base_config = (layout.REPO / "config/redis/redis.conf").read_bytes()
        self.cluster = self.operators = self.registration = None

    # Binding and the revoke-first rule

    def bind(self):
        if self.cluster is None:
            require_no_fixture_owner(self.folder)
            self.cluster = FirstWalkCluster.bind(
                self.folder, self.journal.receipt("cluster"), runner=self.runner,
                before_change=lambda: self.registration.revoke_before_change(),
                administrator=lambda: self.keys.password("postgres"))
            self.operators = owners.Operators(self.cluster, self.keys, self.journal)
            self.registration = Registration(self.cluster, self.operators, self.journal, sleep=self._sleep)
        return self.cluster

    def ensure_registered(self):
        """Keep the active registration only if a fresh observation gives exactly the same artifact."""
        self.require_whole_coordination()
        self.refresh_coordination()
        installation = self.journal.operation("installation")
        latest = self.operators.read_registration()
        artifact, wanted = observe(self.bind(), self.keys, self.base_config, installation_id=installation,
                                   artifact_id=self.journal.operation("artifact"))
        if latest is None or latest["revoked"] or latest["digest"] != wanted:
            self.registration.revoke_before_change()
            if latest is not None:
                artifact, wanted = observe(self.cluster, self.keys, self.base_config, installation_id=installation,
                                           artifact_id=self.journal.replace_operation("artifact"))
        registered = self.registration.register(artifact, wanted)
        updates.settle_restored(self)
        return registered

    def require_whole_coordination(self):
        if self.journal.state("issuer") == "DONE":  # Before that step there is nothing to compare.
            try:
                coordination.require_whole(self.bind(), self.keys)
            except coordination.CoordinationLost:
                self.registration.revoke_before_change()
                raise

    def refresh_coordination(self):
        """After a Redis restart Account may rely on it again only through a newer binding."""
        return coordination.refresh(self.bind(), self.keys, wait_until)

    # The resumable run

    def install(self, last="walk"):
        require(last in STEPS, "Unknown step")
        self.require_installed_checkout()
        if self.options.world_content and self.journal.state("content") == "DONE":
            world_content.require_retained(self.options.world_content, self.journal.receipt("content"))
        self._finish_update()
        self._finish_restart()
        for name in STEPS[:STEPS.index(last) + 1]:
            if name not in _LOCAL and self.cluster is None:
                self.bind()
                self.cluster.follow_node_address()
            if self.journal.state(name) == "DONE" and name != "walk":
                self.out(f"{name}: already done")
                continue
            self.out(f"{name}: running")
            step = getattr(self, "step_" + name.replace("-", "_"))
            if self.journal.state(name) == "ATTEMPTED" and name in _ONCE:
                receipt = self._recover(name)
            else:
                # What fails here can simply be repeated: the once-only part has not begun.
                getattr(self, "prepare_" + name.replace("-", "_"), lambda: None)()
                self.journal.attempt(name)
                receipt = step()
            self.journal.finish(name, receipt)
            self.out(f"{name}: done")

    def _recover(self, name):
        """A once-only step was cut off. Accept only a complete result."""
        if name == "keys" and self.keys.complete:
            return {"complete": True}
        if name == "databases":
            try:
                migration.require_databases(self.cluster)
                return {"databases": sorted(layout.DATABASES.values())}
            except RuntimeError:
                pass
        if name == "migration":
            require(self.journal.state("databases") is None, "The databases exist, so the migration can't start over")
            self.out("migration: it was cut off; starting it over on empty storage")
            migration.start_over(self.cluster)
            return self.step_migration()
        raise OutcomeUnknown(
            f"Step {name} was cut off and cannot be proven complete. Nothing was repeated. "
            "Start over with the discard command; see README, When a step was cut off")

    def step_keys(self):
        require_owner_uid()
        self.keys.generate()
        return {"complete": True}

    def step_terms(self):
        """The operator's own wording, checked before anything exists."""
        return creator_terms.retain(self.folder, self.options, self.journal.operation)

    def step_characters(self):
        """The players' names, checked before anything exists: a character keeps its name for good."""
        return character_names(self.options.characters)

    def step_content(self):
        """The world to publish. Its text stays in the private folder and the owners' databases."""
        return world_content.retain(self.folder, self.options.world_content)

    def _content(self):
        return world_content.read(self.folder, self.journal.receipt("content"))

    def prepare_cluster(self):
        require_no_kind_cluster(self.options.kind, pinned_node_image(), runner=self.runner)

    def step_cluster(self):
        create_kind_cluster(self.folder, self.options.kind, pinned_node_image(),
                            self.journal.operation("cluster-marker"), runner=self.runner)
        kube = ["kubectl", "--kubeconfig", str(self.folder / "kubeconfig"), "--context", f"kind-{layout.CLUSTER}"]
        self.runner([*kube, "create", "namespace", layout.NAMESPACE], None)

        def identity(*names):
            return self.runner([*kube, "get", *names, "-o", "jsonpath={.metadata.uid}"], None).strip()

        container = _container(layout.NODE)
        directories = [f"{layout.NODE_DATA}/{name}" for name in layout.BACKING]
        node = ["docker", "--host", "unix:///var/run/docker.sock", "exec", container["Id"]]
        self.runner([*node, "install", "-d", "-m", "0700", "-o", str(layout.DATA_UID), "-g", str(layout.DATA_UID),
                      *directories], None)
        return {
            "containerId": container["Id"], "nodeUid": identity("node", layout.NODE),
            "clusterUid": identity("namespace", "kube-system"),
            "namespaceUid": identity("namespace", layout.NAMESPACE),
        }

    def step_images(self):
        """Import local images by digest. Nothing is pulled into the cluster."""
        return self.import_images()

    def clean_checkout(self):
        head = self.runner(["git", "-C", str(layout.REPO), "rev-parse", "HEAD"], None).strip()
        dirty = self.runner(["git", "-C", str(layout.REPO), "status", "--porcelain", "--untracked-files=normal"], None)
        require(not dirty.strip(), "The checkout has uncommitted changes, so its images have no exact source")
        return head

    def require_installed_checkout(self):
        """This tool compares the installation with the scripts, manifests and counts of its own checkout."""
        if self.journal.state("images") == "DONE":
            installed = self.journal.receipt("images")["head"]
            require(self.clean_checkout() == installed,
                    f"This installation runs {installed}. Use the checkout of that commit, or update to another one")

    def import_images(self):
        head = self.clean_checkout()
        release = self.options.release and read_release(self.options.release)
        require(not release or release["commit"] == head, "The checkout is not on the commit that the release file names")
        if release:
            local = dict(release["images"])
        else:
            local = {name: runtime_image_tag(head, name) for name in layout.SERVICES}
            local[DRIVER] = f"{DRIVER}:{head}"
            local[layout.MATERIALIZER] = f"firemud-{layout.MATERIALIZER}:{head}"
        for name, reference in local.items():
            label = self.runner(["docker", "--host", "unix:///var/run/docker.sock", "image", "inspect", reference,
                                  "--format", f'{{{{index .Config.Labels "{_SOURCE_LABEL}"}}}}'], None).strip()
            require(label == head, f"{reference} was not built from this checkout")
            if release:
                # The import takes a local name for the exact image that the digest found.
                local[name] = f"firemud-playable-dev-{name}:{head}"
                self.runner(["docker", "--host", "unix:///var/run/docker.sock", "tag", reference, local[name]], None)
        services = {name: local[name] for name in layout.SERVICES}
        for name, source in (("postgres", _postgres_source()), ("redis", REDIS_IMAGE),
                             ("redis-cache", _CACHE_IMAGE)):
            local[name] = f"firemud-playable-dev-{name}:{head}"
            local_backing_image(source, local[name])
        pinned = {
            name: install_smoke_image(self.cluster.scope, reference, head, repository=_REPOSITORY)["runtimeRef"]
            for name, reference in local.items()
        }
        redis = pinned.pop("redis")
        return {"head": head, "release": release["images"] if release else None, "local": services,
                "driver": pinned.pop(DRIVER), "materializer": pinned.pop(layout.MATERIALIZER),
                "workloads": {**dict.fromkeys(layout.REDIS, redis), **pinned}}

    def postgres_major(self):
        return re.search(r"postgres:([0-9]+)", _postgres_source())[1]

    def _overlay(self, images=None):
        images = images or self.journal.receipt("images")
        return self.address.applied(manifests.pinned_overlay(
            self.cluster.render_overlay(), images["workloads"], self.folder.stat().st_uid))

    def _inputs(self):
        serving_ca = self.cluster.get("configmap", "kube-root-ca.crt")["data"]["ca.crt"]
        return [
            manifests.scope_config(self.cluster), *self.keys.public_config(),
            *self.address.applied(self.keys.secrets(self.base_config)),
            trust_config(self.cluster, self.keys, serving_ca),
            creator_terms.configuration(self.folder, self.journal.receipt("terms"), self.cluster,
                                        self.journal.operation)]

    def objects(self, images):
        """Everything one version declares, for an installation that already has its signer and its world."""
        return [*self._inputs(), *self._overlay(images)]

    def step_manifests(self):
        """Secrets and configuration first, then every workload at zero replicas."""
        self.cluster.apply(self._inputs())
        # From here on only the materializer writes the signer Secret, and only Account the public keys.
        missing = [row for row in lifecycle_objects() if self.cluster.find(row["kind"], row["metadata"]["name"]) is None]
        if missing:
            self.cluster.apply(missing)
        return self.apply_objects(self._overlay())

    def apply_objects(self, objects, *, force=False):
        """World's patch follows at once, because World refuses to run as another image than it was told."""
        self.cluster.apply(objects, force=force)
        world = self.cluster.get("deployment", layout.WORLD)
        self.cluster.change("patch", "deployment", layout.WORLD, "--type=strategic", "--patch-file=/dev/stdin",
                            body=manifests.world_identity_patch(world))
        return {"world": world["metadata"]["uid"]}

    def step_backing(self):
        """Retained volumes, bound and still empty."""
        for name in layout.BACKING:
            self.cluster.read("wait", "--for=jsonpath={.status.phase}=Bound", f"pvc/{name}-data", "--timeout=60s",
                              timeout=75)
        return migration.storage_pins(self.cluster)

    def step_migration(self):
        receipt = migration.run_migration(
            self.cluster, manifests.deployments(self._overlay()), self.keys, self.base_config,
            self.journal.receipt("images")["driver"], self.journal.operation)
        return receipt

    def prepare_databases(self):
        """Starting PostgreSQL again changes no data."""
        self.cluster.start("postgres")
        migration.require_verified(self.cluster, self.journal.receipt("migration"))

    def step_databases(self):
        migration.create_databases(self.cluster, self.keys)
        return {"databases": sorted(layout.DATABASES.values())}

    def step_coordination(self):
        """Start Redis with its final Secret; the migration's login no longer exists."""
        self.cluster.start(*layout.REDIS)
        return {"storage": migration.storage_pins(self.cluster), **self.refresh_coordination()}

    def step_account_and_design(self):
        self.cluster.start(*_AUTHORING)
        return {"started": list(_AUTHORING)}

    def step_signer(self):
        game_session = manifests.deployments(self._overlay())[layout.GAME_SESSION]
        return SignerLifecycle(
            self.cluster, self.keys, owners.call, image=self.journal.receipt("images")["materializer"],
            game_session=game_session, sleep=self._sleep, out=self.out).establish()

    def step_creator(self):
        return {"accountId": self.operators.register_person("creator")}

    def _creator(self):
        return self.journal.receipt("creator")["accountId"]

    def step_creator_terms(self):
        """Show what Account installed, then record the person's own answer."""
        terms = self.operators.read_creator_terms(self._creator())
        require(digest(terms["document"]) == self.journal.receipt("terms")["document"],
                "Account shows another document than the one you gave")
        creator_terms.show(terms, self.out)
        require(self.options.accept_creator_terms,
                "Read the terms above. If you accept them and the statement is true, repeat with --accept-creator-terms")
        return self.operators.accept_creator_terms(terms)

    def step_players(self):
        """People who play. A creator's own membership never allows play (ADR 0025), so each is a separate account."""
        return {person: self.operators.register_person(person) for person in layout.PLAYERS}

    def step_tenant(self):
        self.refresh_coordination()
        party = self.journal.receipt("creator-terms")["creatorPartyId"]
        return {"draftRequest": self.operators.create_tenant(self._creator(), party).hex()}

    def step_draft(self):
        raw = self.operators.create_initial_draft(bytes.fromhex(self.journal.receipt("tenant")["draftRequest"]))
        if raw is None:
            # The tenant stays. Repeating its step returns a request that carries the new operations.
            self.journal.attempt("tenant")
            for name in ("draft-operator", "draft-target", "draft-source-registration"):
                self.journal.replace_operation(name)
            raise RuntimeError("The Draft was not created, and that request never will create one. "
                               "Run the same command again: it uses new operations")
        initial = decode_initial_draft_receipt(raw)
        require(initial["tenantSlug"] == layout.TENANT_SLUG and initial["worldSlug"] == layout.WORLD_SLUG
                and initial["creatorAccountId"] == self._creator(), "The Draft belongs to another tenant")
        return {"receipt": raw.hex()}

    def _receipt(self):
        return bytes.fromhex(self.journal.receipt("draft")["receipt"])

    def step_target(self):
        """Write the descriptor once. World mounts it and refuses any other bytes."""
        raw = target_descriptor(decode_initial_draft_receipt(self._receipt()), cluster_uid=self.cluster.cluster_uid,
                                namespace_uid=self.cluster.namespace_uid)
        wanted = manifests.target_config(raw)
        found = self.cluster.find("configmap", "playable-dev-target")
        if found is None:
            self.cluster.apply([wanted])
            found = self.cluster.get("configmap", "playable-dev-target")
        require(found["data"] == wanted["data"] and found.get("immutable") is True,
                "Another target descriptor is already installed")
        return {"sha256": wanted["data"]["sha256"]}

    def step_owners(self):
        self.cluster.start(*_TARGET_OWNERS)
        return {"started": list(_TARGET_OWNERS)}

    def step_deliver(self):
        return {"worldIdentityReceipt": digest(self.operators.deliver(self._receipt()))}

    def step_commit(self):
        """Commit only the world in the retained content file."""
        content = self._content()
        try:
            draft, draft_digest = self.operators.prepare(self._receipt(), content)
        except owners.ContentRefused as refused:
            # Nothing was reserved, so another file may still take this one's place.
            source = self.journal.receipt("content")["file"]
            self.journal.attempt("content")
            raise RuntimeError(f"{source} was refused: {refused}. Nothing was published. "
                               "Correct it and repeat with --world-content") from None
        world_content.require_prepared(draft, content)
        return {"commitId": self.operators.commit(self._receipt(), content, draft_digest),
                "reviewedDraftDigest": draft_digest}

    def step_publish(self):
        self.operators.publish(self._receipt())
        return owners.read_published_release(self.cluster, decode_initial_draft_receipt(self._receipt()),
                                             self.journal.receipt("commit")["commitId"])

    def step_game_session(self):
        self.cluster.start(layout.GAME_SESSION)
        migration.create_command_operator(self.cluster)
        return {"started": [layout.GAME_SESSION]}

    def step_register(self):
        return self.ensure_registered()

    def step_launch(self):
        """One claim, then the launch by operation ID alone. A used ID is only ever repeated."""
        self.ensure_registered()
        operation = self.journal.operation("launch")
        if owners.launch_state(self.cluster, operation) == "LOST":
            require(self.options.new_launch,
                    "LAUNCH_AUTHORIZATION_LOST: Game Session recorded the launch, but Account's one-time permission for "
                    "it never arrived and its five minutes are over. That launch can never run and nothing was started. "
                    "Repeat the command once with --new-launch to use a new permission")
            operation = self.journal.replace_operation("launch")
        if owners.launch_state(self.cluster, operation) == "UNUSED":
            if self.journal.operation("launch-claimed") == operation:
                # An earlier claim was cut off. Wait until its hold is over, then look once more.
                self._sleep(_HOLD_SECONDS)
                if owners.launch_state(self.cluster, operation) == "UNUSED":
                    operation = self.journal.replace_operation("launch")
            if owners.launch_state(self.cluster, operation) == "UNUSED":
                request = launch_request(operation, decode_initial_draft_receipt(self._receipt()),
                                         self.journal.receipt("publish"))
                self.journal.set_operation("launch-claimed", operation)
                self.operators.claim_launch(self._receipt(), operation, request)
        try:
            return self.operators.launch(operation)
        except OutcomeUnknown:
            if owners.launch_state(self.cluster, operation) != "ENDED":
                raise
            if owners.launch_is_active(self.cluster, operation):
                raise RuntimeError(
                    "LAUNCH_HELD: World's game is running, but the launch ran out of time before players were let in. "
                    "Run the same command once more in case a service was briefly unavailable. If this appears again, "
                    "no retry can finish the launch and it needs a person to settle it. Keep the cluster") from None
            raise RuntimeError(
                "LAUNCH_ENDED: the launch ran out of time before World started the game. Account is settling it. Wait "
                "a few minutes and run the same command again: once it is settled, a new launch follows by itself") from None

    def step_issuer(self):
        """The launch call opened the pointer and the issuer. Confirm both from Game Session's own rows."""
        tenant = decode_initial_draft_receipt(self._receipt())["tenantId"]
        raw = self.cluster.sql("game_session_service", f"""
SELECT json_build_object(
  'pointers', (SELECT json_agg(json_build_array(world_slug, realm_slug, admission_state, visible))
     FROM gameplay_admission_pointer WHERE target_namespace='{layout.NAMESPACE}' AND canonical_tenant_id='{tenant}'),
  'issuers', (SELECT count(*) FROM game_session_canonical_issuer_installed_anchor
     WHERE issuer_id='firemud-account-service'),
  'realm', (SELECT json_agg(playable_state_namespace_id) FROM game_session_canonical_realm_catalog
     WHERE target_namespace='{layout.NAMESPACE}' AND canonical_tenant_id='{tenant}' AND world_slug='{layout.WORLD_SLUG}'));""")
        found = json.loads(raw)
        require(found["pointers"] == [[layout.WORLD_SLUG, layout.REALM_SLUG, "OPEN", True]], "The realm is not OPEN")
        require(found["issuers"] == 1, "The issuer bootstrap is not installed")
        require(found["realm"] is not None and len(found["realm"]) == 1, "Expected exactly one launched realm")
        return {"playableStateNamespaceId": found["realm"][0]}

    def step_ingress(self):
        """Starting anything revokes, so the installation is observed and registered again afterwards."""
        self.cluster.start(*layout.INGRESS)
        return self.ensure_registered()

    def step_browser(self):
        return self.open_browser()

    def open_browser(self):
        """A new Coordination Redis cannot prove which browser tokens were spent, so every old one must expire first."""
        def opened():
            found = self.operators.read_browser_admission()
            if not found["open"] and time.time() * 1000 > found["quarantineUntil"] + 500:
                found = self.operators.open_browser_admission(found["fence"])
            return found["open"]

        wait_until(opened, 300, "Gateway to open the browser connection")
        return {"browser": "OPEN"}

    def step_join(self):
        """Each player joins as any player would. A second JOIN returns the membership unchanged."""
        self.ensure_registered()
        for person in layout.PLAYERS:
            join_world(self.cluster, self.keys, person)
        return {"joined": list(layout.PLAYERS)}

    def step_assignment(self):
        """The creator orders one character for each player; only a joined player can receive one."""
        self.ensure_registered()
        players = self.journal.receipt("players")
        try:
            names = self.journal.receipt("characters")
            return {person: self.operators.assign_character(person, players[person], names[person])
                    for person in layout.PLAYERS}
        except owners.PlayerNotEligible as refused:
            # Nothing was ordered for this player, so the retained operation stays usable after another JOIN.
            self.journal.attempt("join")
            raise RuntimeError(f"{refused}. Nothing was ordered for them, and any earlier order stands. "
                               "Run the same command again: the players join first") from None

    def step_walk(self):
        self.ensure_registered()
        unchecked = [person for person in layout.PLAYERS if self.journal.state(f"start-room-{person}") is None]
        content = self._content()
        with self.answering() as attestor:
            return {"sessions": walking_proof(
                self.cluster, self.keys, self.restart_services, route=world_content.route(content),
                topics=world_content.topics(content), unchecked=unchecked, playing=attestor.play,
                checked=lambda person: self.journal.finish(f"start-room-{person}", {"seen": True}))}

    def answering(self):
        tenant = decode_initial_draft_receipt(self._receipt())["tenantId"]
        realm = self.journal.receipt("issuer")["playableStateNamespaceId"]
        grants = [{"accountId": account, "tenantId": tenant, "playableStateNamespaceId": realm}
                  for account in self.journal.receipt("players").values()]
        return serve_initial_account(self.cluster, self.keys, self.operators, self.journal, grants)

    # Operator commands

    def publish_world(self):
        """Publish a second release. Never change the running installation or its journal."""
        require(self.journal.state("assignment") == "DONE", "Finish the installation first")
        require(all(self.journal.state(step) != "ATTEMPTED" for step in ("update", "restore", "restart")),
                "Finish the interrupted maintenance before publishing")
        self.bind()
        installed = self._receipt()
        first = decode_initial_draft_receipt(installed)
        folder = private_folder(self.folder / "successor")
        journal = Journal(folder)
        path = self.options.world_content
        if journal.state("content") != "DONE":
            require(path, "Give the next built world with --world-content")
            journal.finish("content", world_content.retain(folder, path, walk=False))
        elif path:
            world_content.require_retained(path, journal.receipt("content"))
        content = world_content.read(folder, journal.receipt("content"))
        operators = owners.Operators(self.cluster, self.keys, journal)
        request = successor_request(installed, journal)
        if journal.state("draft") != "DONE":
            raw = operators.create_initial_draft(request)
            if raw is None:
                # Use fresh IDs only after a durable refusal of this exact operation.
                journal.replace_operations("draft-operator", "draft-target")
                raise RuntimeError("The update Draft was never created. Repeat to request another")
            next_version = decode_initial_draft_receipt(raw, successor=request)
            require(all(first[key] == next_version[key] for key in (
                "tenantId", "creatorAccountId", "sourceOperationId", "sourceEvidenceDigest", "worldIntakeRequestId")),
                "The update belongs to another world")
            journal.finish("draft", {"receipt": raw.hex()})
        raw = bytes.fromhex(journal.receipt("draft")["receipt"])
        version = decode_initial_draft_receipt(raw, successor=request)
        if journal.state("deliver") != "DONE":
            journal.finish("deliver", {"worldIdentityReceipt": digest(operators.deliver(raw))})
        if journal.state("commit") != "DONE":
            if journal.state("review") != "DONE":
                try:
                    draft, reviewed = operators.prepare(raw, content)
                except owners.ContentRefused as refused:
                    journal.attempt("content")
                    raise RuntimeError(f"Correct the file and repeat with --world-content. {refused}") from None
                world_content.require_prepared(draft, content)
                journal.finish("review", {"digest": reviewed})
            reviewed = journal.receipt("review")["digest"]
            journal.finish("commit", {"commitId": operators.commit(raw, content, reviewed)})
        if journal.state("publish") != "DONE":
            operators.publish(raw)
        release = owners.read_published_release(self.cluster, version, journal.receipt("commit")["commitId"])
        if journal.state("publish") == "DONE":
            require(journal.receipt("publish") == release, "The published release has changed")
        else:
            journal.finish("publish", release)
        self.out(f"Published {version['versionId']}. Players still enter {first['versionId']}")

    def play(self):
        """Let a person on this machine log in and walk by hand until they stop it."""
        self.require_installed_checkout()
        if self.options.service:
            self.serve()
            return
        self.bind()
        self._finish_update()
        if not self._finish_restart():
            self.open_browser()
            self.ensure_registered()
        if self.address.origin:
            wait_for_clock(self.cluster, self.out)
        with self.answering() as attestor:
            self.allow_publication()
            keep_open(self.cluster, self.keys, attestor, before_play=self._give_up_start_rooms, out=self.out)

    def _give_up_start_rooms(self):
        """Whoever plays now may walk away, so a later proof can't expect the school any more."""
        for person in layout.PLAYERS:
            if self.journal.state(f"start-room-{person}") is None:
                self.out(f"play: nobody has checked yet that the {person} starts in the first room; now it can't be checked")
                self.journal.attempt(f"start-room-{person}")

    def serve(self):
        """Keep the game open for a service manager, also after the machine or a service restarted."""
        start_own_node(self.journal.receipt("cluster")["containerId"], runner=self.runner)
        self.reregister()
        wait_for_clock(self.cluster, self.out, waiting=still_starting)  # It reads the database, so not any earlier.
        registered = processes(self.cluster)
        # Again, after looking: a service that restarted since the first time is either registered now, and then
        # differs from what was seen, or was seen. Without a restart this changes nothing.
        self.ensure_registered()
        with self.answering() as attestor:
            self.allow_publication()
            serve(self.cluster, attestor, telnet_port=self.options.telnet_port, gateway_port=self.options.gateway_port,
                  before_play=self._give_up_start_rooms,
                  proxy_port=self.options.telnet_proxy_port if self.address.origin else None,
                  registered=registered, processes=lambda: processes(self.cluster), out=self.out)

    def public(self):
        """Give the installation its public name, now and for every later version."""
        require_maintenance_publication_idle(self.folder, "public", self.journal)
        require_origin(self.options.origin)
        self.bind()
        self._finish_update()
        self.journal.attempt("restart")  # Written first: if this is cut off, the next command restarts the services.
        self.address.write_edge(self.keys)
        self.address.keep(self.options.origin)  # Last, so that a public name always has its proxy's files.
        self.out(f"public: {self.options.origin}; restarting the services")
        self.restart_services()

    def _apply_address(self):
        """While the services are stopped. The next restart does it again if this one is cut off."""
        if self.address.origin is None:
            return
        rows = self.objects(self.journal.receipt("images"))
        self.cluster.apply([row for row in rows if self.address.changes(row)], force=True)

    def backup(self):
        self.bind()
        self._finish_update()
        self._finish_restart()
        backups.backup(self, self.options.to)

    def restore(self):
        self.bind()
        self._finish_update(discard=self.options.discard_current and self.options.to is None)
        backups.restore(self, self.options.source, keep=self.options.to)

    def restart_services(self):
        """Stop and start every service on the same volumes, then register the new processes."""
        require_maintenance_publication_idle(self.folder, "restart-services", self.journal)
        self.require_installed_checkout()
        self.bind()
        self._finish_update()
        self.journal.attempt("restart")  # Written first: any later command finishes a restart that was cut off.
        self.stop_services()
        self._apply_address()
        self.start_services()
        self.open_browser()
        registered = self.ensure_registered()
        self.journal.finish("restart", {})
        return registered

    def stop_services(self):
        self.cluster.stop(*reversed(layout.INGRESS))
        self.cluster.stop(layout.GAME_SESSION, *_TARGET_OWNERS, *_AUTHORING)

    def start_services(self):
        self.cluster.follow_node_address()
        self.refresh_coordination()
        self.cluster.start(*_AUTHORING)
        self._require_listeners(layout.ACCOUNT)
        self.cluster.start(*_TARGET_OWNERS)
        self.cluster.start(layout.GAME_SESSION)
        self.cluster.start(*layout.INGRESS)

    def update(self):
        """Move to the version of this checkout and keep the world. Returns whether anything changed."""
        self.bind()
        require(self.journal.state("restart") != "ATTEMPTED",
                "A restart was cut off. First run `reregister` from the checkout of the installed version")
        require(self.journal.state("restore") != "ATTEMPTED",
                "Finish the restore first with `reregister` from the checkout of the installed version")
        # Undoing an update that was cut off needs only what it left behind, not the new version's file.
        cut_off = self.journal.state(updates.STEP) == "ATTEMPTED"
        return updates.update(self, None if cut_off else read_release(self.options.release))

    def _finish_update(self, *, discard=False):
        """Always undo an interrupted update. Only an explicit discard can replace a pending backup or data restore."""
        backup = self.journal.backup_attempted()
        if self.journal.state(updates.STEP) == "ATTEMPTED" and not (backup and discard):
            self.out("backup: was cut off, starting the game again" if backup
                     else "update: was cut off, putting the version before it back")
            self.bind()
            updates.put_back(self)
        if self.journal.state("restore") == "ATTEMPTED" and not discard:
            self.out("restore: finishing the interrupted restore")
            self.bind()
            backups.finish_restore(self)

    def _finish_restart(self):
        """If an earlier restart was cut off, its services may still be stopped. Start it over."""
        if self.journal.state("restart") != "ATTEMPTED":
            return None
        self.out("restart-services: was cut off, running it again")
        return self.restart_services()

    def _require_listeners(self, service):
        wait_until(lambda: self.cluster.first_walk_up(service), 300, f"{service}'s private listeners")

    def reregister(self):
        """After a PC restart every process is new. Storage first, then the services, then World's registration."""
        self.require_installed_checkout()
        wait_until(self.bind, 300, "the cluster to answer")
        self._finish_update()
        require(self.journal.state("register") == "DONE", "Nothing was registered yet; run install again")

        def is_up(name):
            # Just after a machine restart Kubernetes still shows how things were. Only a node that knows the
            # Pod again can run a command in it, and what it shows after that is about the new process.
            self.cluster.exec(name, "true")
            return self.cluster.pod_of(name)

        def ready(names):
            for name in names:
                self.cluster.read("rollout", "status", f"deployment/{name}", "--timeout=600s", timeout=615)
                wait_until(lambda name=name: is_up(name), 600, f"{name} to be ready")

        if self.journal.state("restart") == "ATTEMPTED":
            # World may be one of the stopped services. If it is not, it must revoke before the first change.
            ready(layout.BACKING)
            wait_until(lambda: self.registration.revoke_before_change() or True, 600, "World to revoke")
            return self._finish_restart()
        # The refresh changes Account, and before any change World revokes the old registration.
        ready((*layout.BACKING, layout.WORLD))
        self.cluster.follow_node_address()
        self.refresh_coordination()
        ready(layout.DATABASES)
        self._require_listeners(layout.ACCOUNT)
        if self.journal.state("browser") == "DONE":
            ready(layout.INGRESS)
            self.open_browser()
        return self.ensure_registered()

    def discard(self):
        """Give up an installation that has no world yet. Only this folder's own cluster is ever deleted."""
        # A tenant that Account never confirmed has no Draft, so it cannot hold a world.
        # The Draft step starts only once it is confirmed, and may send the tenant step round again.
        require(self.journal.state("tenant") != "DONE" and self.journal.state("draft") is None,
                "This installation has a tenant, so its cluster may hold a world; nothing was deleted")
        require(self.options.kind, "Give the kind program with --kind")
        created = self.journal.receipt("cluster")["containerId"] if self.journal.state("cluster") == "DONE" else None
        deleted = delete_own_cluster(self.folder, self.options.kind, self.journal.operation("cluster-marker"),
                                     created=created, runner=self.runner)
        self.out(("The cluster was deleted. " if deleted else "There was no cluster. ")
                  + "Start again with a new, empty folder; this one holds only keys of the discarded installation")

    def status(self):
        for name in STEPS:
            self.out(f"{name}: {self.journal.state(name) or 'NOT STARTED'}")
        if self.journal.state("images") == "DONE":
            receipt = self.journal.receipt("images")
            self.out(f"version: {receipt['head']}")
            identity = recorded_service_release_identity(receipt)
            self.out(f"recorded-service-release: {identity or 'unavailable'}")
        if self.address.origin:
            self.out(f"public name: {self.address.origin}")
        if self.keys.complete:
            self.out(f"certificates between the services are valid until {self.keys.valid_until():%Y-%m-%d}")
        if self.journal.state(updates.STEP) == "ATTEMPTED":
            self.out("backup: was cut off; the next command starts the game again" if self.journal.backup_attempted()
                     else "update: was cut off; the next command puts the version before it back")
        if self.journal.state("restore") == "ATTEMPTED":
            self.out("restore: incomplete. Resume it or use restore --from DIR --discard-current to replace it")
        known = self.journal.registration
        self.out("registration, as last recorded here: " + ("none" if known is None else f"{known['state']} revision {known['revision']}"))


def _postgres_source():
    return pinned_postgres_source((layout.REPO / "docker/docker-compose.yml").read_text(encoding="utf-8"))


def character_names(names):
    """Account's own rule: one word that is safe to show and that any player can type to reach this character."""
    require(names, "Name the two characters with --characters FIRST SECOND")
    for name in names:
        require(re.fullmatch("[A-Za-z]{2,20}", name) and name.lower() not in _RESERVED_NAMES,
                f"{name!r} can't be a character's name: use one word of 2 to 20 letters A to Z")
    require(len({name.lower() for name in names}) == len(layout.PLAYERS), "Each character needs its own name")
    return dict(zip(layout.PLAYERS, names, strict=True))


def pinned_node_image():
    """The repository's own Kind node pin."""
    pins = dict(line.split("=", 1) for line in (layout.REPO / "config/workflow-tool-versions.env").read_text(
        encoding="utf-8").splitlines() if "=" in line and not line.startswith("#"))
    return f"kindest/node:{pins['KIND_NODE_IMAGE_VERSION']}@{pins['KIND_NODE_IMAGE_DIGEST']}"


def arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=(
        "install", "walk", "play", "publish-world", "restart-services", "reregister", "update", "public", "backup", "restore",
        "status", "discard", "clear-clock-hold"))
    parser.add_argument("--folder", type=Path, required=True, help="owner-only folder outside every checkout")
    parser.add_argument("--kind", type=Path, help="absolute path of the kind program (first run, discard)")
    parser.add_argument("--creator-terms", type=Path, help="your creator terms facts, a JSON file (first run)")
    parser.add_argument("--creator-terms-document", type=Path, help="the exact terms text to show (first run)")
    parser.add_argument("--release", type=Path, help="a published version, a JSON file (update; install without building)")
    parser.add_argument("--characters", nargs=len(layout.PLAYERS), metavar="NAME",
                        help="the names of the two players' characters (first run)")
    parser.add_argument("--world-content", type=Path,
                        help="the built content file of the world to publish (install or publish-world)")
    parser.add_argument("--until", choices=STEPS, default="walk", help="stop after this step")
    parser.add_argument("--accept-creator-terms", action="store_true", help="accept the shown terms as the creator")
    parser.add_argument("--new-launch", action="store_true", help="only after LAUNCH_AUTHORIZATION_LOST")
    parser.add_argument("--service", action="store_true", help="play: for a service manager instead of a person")
    parser.add_argument("--telnet-port", type=int, default=TELNET_PORT, help="play --service: Telnet port on 127.0.0.1")
    parser.add_argument("--gateway-port", type=int, default=WEBSOCKET_PORT, help="play --service: Gateway's port")
    parser.add_argument("--telnet-proxy-port", type=int, default=PROXY_PORT,
                        help="play --service: port on 127.0.0.1 for the public name's Telnet proxy")
    parser.add_argument("--origin", help="public: the page's address, for example https://play.example.org")
    parser.add_argument("--to", type=Path, help="backup: a new or empty private folder; restore: save the present world there first")
    parser.add_argument("--from", type=Path, dest="source", help="restore: a folder that backup wrote")
    parser.add_argument("--discard-current", action="store_true", help="restore: lose the present world for good")
    return parser.parse_args(argv)


def main(argv=None):
    options, tool = arguments(argv), None
    try:
        folder = private_folder(options.folder)
        # Status only reads, so it also answers while the game is kept open.
        lock = nullcontext() if options.command == "status" else install_lock(
            folder, publishing=options.command == "publish-world")
        with lock as allow_publication:
            tool = FirstWalkInstall(folder, options)
            require_maintenance_publication_idle(folder, options.command, tool.journal)
            if options.command == "play":
                tool.allow_publication = allow_publication
            if options.command not in ("status", "discard", "update"):
                tool.require_installed_checkout()
            if options.command == "status":
                tool.status()
            elif options.command == "install":
                require(tool.journal.state("cluster") == "DONE" or options.kind, "The first run needs --kind")
                tool.install(options.until)
            elif options.command == "publish-world":
                tool.publish_world()
            elif options.command == "walk":
                require(tool.journal.state("assignment") == "DONE", "Finish the installation first")
                tool.install()
            elif options.command == "play":
                require(tool.journal.state("assignment") == "DONE", "Finish the installation first")
                tool.play()
            elif options.command == "clear-clock-hold":
                require(all(tool.journal.state(step) != "ATTEMPTED" for step in (updates.STEP, "restore")),
                        "Finish the interrupted update or restore before clearing the public clock hold")
                clear_clock_hold(tool.bind())
                tool.out("Public clock hold cleared. No ports opened")
            elif options.command == "restart-services":
                require(tool.journal.state("ingress") == "DONE", "Finish the installation first")
                tool.restart_services()
            elif options.command == "update":
                require(options.release or tool.journal.state(updates.STEP) == "ATTEMPTED",
                        "Name the version with --release")
                require(tool.journal.state("assignment") == "DONE", "Finish the installation first")
                tool.update()
            elif options.command == "public":
                require(options.origin, "Give --origin")
                require(tool.journal.state("assignment") == "DONE", "Finish the installation first")
                tool.public()
            elif options.command == "backup":
                require(options.to, "Name an empty folder with --to")
                require(tool.journal.state("assignment") == "DONE", "Finish the installation first")
                tool.backup()
            elif options.command == "restore":
                require(options.source, "Name the backup with --from")
                require((options.to is None) == options.discard_current,
                        "Save the present world first with --to DIR, or lose it for good with --discard-current")
                tool.restore()
            elif options.command == "discard":
                tool.discard()
            else:
                tool.reregister()
    except updates.NeedsNewWorld as refused:
        print(f"Stopped: {refused}", file=sys.stderr)
        return NEEDS_NEW_WORLD
    except updates.PutBack as undone:
        print(f"Stopped: {undone}", file=sys.stderr)
        return PUT_BACK
    except coordination.CoordinationLost as lost:
        print(f"Stopped: {lost}", file=sys.stderr)
        return NEEDS_RESTORE
    except (OutcomeUnknown, RuntimeError, ValueError, subprocess.SubprocessError, OSError) as failure:
        # Never the command or its output: only what this tool itself wrote.
        text = str(failure) if isinstance(failure, (RuntimeError, ValueError)) else type(failure).__name__
        print(f"Stopped: {text}", file=sys.stderr)
        cut_off = tool is not None and any(tool.journal.state(step) == "ATTEMPTED" for step in (updates.STEP, "restore"))
        return UPDATE_NEEDS_A_PERSON if cut_off else 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
