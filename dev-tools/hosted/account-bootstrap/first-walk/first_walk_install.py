#!/usr/bin/env python3
"""Install and walk FireMUD's ordinary first walk in its own Kind cluster. See README.md."""

import argparse
import json
import subprocess
import sys
import time
from pathlib import Path

import first_walk_layout as layout
import first_walk_manifests as manifests
import first_walk_migration as migration
import first_walk_operators as owners
from first_walk_attestor import require_no_fixture_owner, serve_initial_account
from first_walk_cluster import FirstWalkCluster, _container, create_kind_cluster, require_owner_uid
from first_walk_keys import InstallKeys
from first_walk_proof import walking_proof
from first_walk_registration import Registration, observe
from first_walk_state import InterfaceMissing, Journal, OutcomeUnknown, install_lock, private_folder
from first_walk_wire import decode_initial_draft_receipt, digest, launch_request, target_descriptor
from kind_coordination_tls import REDIS_IMAGE
from kind_native_backing import require, run
from kind_smoke_images import install_smoke_image
from run_installed_smoke import local_backing_image, pinned_postgres_source, runtime_image_tag

_REPOSITORY = "docker.io/library/firemud-playable-dev"
_SOURCE_LABEL = "net.firedevops.firemud.play.source"  # Written by play-proof.sh build.
_AUTHORING = (layout.ACCOUNT, layout.GAME_DESIGN)
_TARGET_OWNERS = (layout.WORLD, layout.ENTITY, layout.AUTOMATION, layout.GAME_LOGIC)
_HOLD_SECONDS = 35  # Account's 30-second hold plus the two clocks' difference.
STEPS = (
    "keys", "cluster", "images", "manifests", "backing", "migration", "databases", "coordination",
    "account-and-design", "creator", "tenant", "draft", "target", "owners", "deliver", "commit", "publish",
    "game-session", "register", "launch", "issuer", "assignment", "ingress", "walk",
)
# A started step of these cannot be repeated. Its own read-back decides, or the tool stops.
_ONCE = {"keys", "cluster", "migration", "databases", "creator"}


class FirstWalkInstall:
    def __init__(self, folder, options, *, runner=run, sleep=time.sleep, out=print):
        self.folder, self.options, self._runner, self._sleep, self._out = folder, options, runner, sleep, out
        self.journal = Journal(folder)
        self.keys = InstallKeys(folder)
        self.base_config = (layout.REPO / "config/redis/redis.conf").read_bytes()
        self.cluster = self.operators = self.registration = None

    # Binding and the revoke-first rule

    def bind(self):
        if self.cluster is None:
            require_no_fixture_owner(self.folder)
            self.cluster = FirstWalkCluster.bind(
                self.folder, self.journal.receipt("cluster"), runner=self._runner,
                before_change=lambda: self.registration.revoke_before_change(),
                administrator=lambda: self.keys.password("postgres"))
            self.operators = owners.Operators(self.cluster, self.keys, self.journal)
            self.registration = Registration(self.cluster, self.operators, self.journal)
        return self.cluster

    def ensure_registered(self):
        """Keep the active registration only if a fresh observation gives exactly the same artifact."""
        installation = self.journal.operation("installation")
        latest = self.operators.read_registration()
        artifact, wanted = observe(self.bind(), self.keys, self.base_config, installation_id=installation,
                                   artifact_id=self.journal.operation("artifact"))
        if latest is None or latest["revoked"] or latest["digest"] != wanted:
            self.registration.revoke_before_change()
            if latest is not None:
                artifact, wanted = observe(self.cluster, self.keys, self.base_config, installation_id=installation,
                                           artifact_id=self.journal.replace_operation("artifact"))
        return self.registration.register(artifact, wanted)

    # The resumable run

    def install(self, last="walk"):
        require(last in STEPS, "Unknown step")
        for name in STEPS[:STEPS.index(last) + 1]:
            if name not in ("keys", "cluster") and self.cluster is None:
                self.bind()
            if self.journal.state(name) == "DONE" and name != "walk":
                self._out(f"{name}: already done")
                continue
            self._out(f"{name}: running")
            step = getattr(self, "step_" + name.replace("-", "_"))
            if self.journal.state(name) == "ATTEMPTED" and name in _ONCE:
                receipt = self._recover(name)
            else:
                self.journal.attempt(name)
                receipt = step()
            self.journal.finish(name, receipt)
            self._out(f"{name}: done")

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
        raise OutcomeUnknown(
            f"Step {name} was cut off and cannot be proven complete. Nothing was repeated. "
            "See README, When a step was cut off")

    def step_keys(self):
        require_owner_uid()
        self.keys.generate()
        return {"complete": True}

    def step_cluster(self):
        create_kind_cluster(self.folder, self.options.kind, pinned_node_image(), runner=self._runner)
        kube = ["kubectl", "--kubeconfig", str(self.folder / "kubeconfig"), "--context", f"kind-{layout.CLUSTER}"]
        self._runner([*kube, "create", "namespace", layout.NAMESPACE], None)

        def identity(*names):
            return self._runner([*kube, "get", *names, "-o", "jsonpath={.metadata.uid}"], None).strip()

        container = _container(layout.NODE)
        directories = [f"{layout.NODE_DATA}/{name}" for name in layout.BACKING]
        node = ["docker", "--host", "unix:///var/run/docker.sock", "exec", container["Id"]]
        self._runner([*node, "install", "-d", "-m", "0700", "-o", str(layout.DATA_UID), "-g", str(layout.DATA_UID),
                      *directories], None)
        return {
            "containerId": container["Id"], "nodeUid": identity("node", layout.NODE),
            "clusterUid": identity("namespace", "kube-system"),
            "namespaceUid": identity("namespace", layout.NAMESPACE),
        }

    def step_images(self):
        """Import locally built images by digest. Nothing is pulled into the cluster."""
        head = self._runner(["git", "-C", str(layout.REPO), "rev-parse", "HEAD"], None).strip()
        dirty = self._runner(["git", "-C", str(layout.REPO), "status", "--porcelain", "--untracked-files=no"], None)
        require(not dirty.strip(), "The checkout has uncommitted changes, so its images have no exact source")
        local = {name: runtime_image_tag(head, name) for name in layout.SERVICES}
        for reference in (*local.values(), f"firemud-game-session-migration-driver:{head}"):
            label = self._runner(["docker", "--host", "unix:///var/run/docker.sock", "image", "inspect", reference,
                                  "--format", f'{{{{index .Config.Labels "{_SOURCE_LABEL}"}}}}'], None).strip()
            require(label == head, f"{reference} was not built from this checkout")
        compose = (layout.REPO / "docker/docker-compose.yml").read_text(encoding="utf-8")
        for name, source in (("postgres", pinned_postgres_source(compose)), ("redis", REDIS_IMAGE)):
            local[name] = f"firemud-playable-dev-{name}:{head}"
            local_backing_image(source, local[name])
        local["driver"] = f"firemud-game-session-migration-driver:{head}"
        pinned = {
            name: install_smoke_image(self.cluster.scope, reference, head, repository=_REPOSITORY)["runtimeRef"]
            for name, reference in local.items()
        }
        redis = pinned.pop("redis")
        return {"head": head, "driver": pinned.pop("driver"), "workloads": {**pinned, **dict.fromkeys(layout.REDIS, redis)}}

    def _overlay(self):
        return manifests.pinned_overlay(self.cluster.render_overlay(), self.journal.receipt("images")["workloads"])

    def step_manifests(self):
        """Secrets and configuration first, then every workload at zero replicas."""
        self.cluster.apply([
            manifests.scope_config(self.cluster), *self.keys.public_config(), *self.keys.secrets(self.base_config)])
        self.cluster.apply(self._overlay())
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

    def step_databases(self):
        self.cluster.start("postgres")
        migration.require_verified(self.cluster, self.journal.receipt("migration"))
        migration.create_databases(self.cluster, self.keys)
        return {"databases": sorted(layout.DATABASES.values())}

    def step_coordination(self):
        """Start Redis with its final Secret; the migration's login no longer exists."""
        self.cluster.start(*layout.REDIS)
        return {"storage": migration.storage_pins(self.cluster)}

    def step_account_and_design(self):
        self.cluster.start(*_AUTHORING)
        return {"started": list(_AUTHORING)}

    def step_creator(self):
        return {"accountId": self.operators.create_creator()}

    def _creator(self):
        return self.journal.receipt("creator")["accountId"]

    def step_tenant(self):
        require(self.options.accept_creator_terms,
                "Creating the tenant records your consent as its creator; repeat with --accept-creator-terms")
        return {"draftRequest": self.operators.create_tenant(self._creator()).hex()}

    def step_draft(self):
        raw = self.operators.create_initial_draft(bytes.fromhex(self.journal.receipt("tenant")["draftRequest"]))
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
        """Commit only the world that was reviewed in Git."""
        draft, draft_digest = self.operators.prepare(self._receipt())
        require_reviewed_content(draft)
        return {"commitId": self.operators.commit(self._receipt(), draft_digest), "reviewedDraftDigest": draft_digest}

    def step_publish(self):
        self.operators.publish(self._receipt())
        return owners.read_published_release(self.cluster, decode_initial_draft_receipt(self._receipt()),
                                             self.journal.operation("draft-commit"))

    def step_game_session(self):
        self.cluster.start(layout.GAME_SESSION)
        return {"started": [layout.GAME_SESSION]}

    def step_register(self):
        return self.ensure_registered()

    def step_launch(self):
        """One claim, then the launch by operation ID alone. A used ID is only ever repeated."""
        self.ensure_registered()
        operation = self.journal.operation("launch")
        if not owners.launch_attempted(self.cluster, operation):
            if self.journal.operation("launch-claimed") == operation:
                # An earlier claim was cut off. Wait until its hold is over, then look once more.
                self._sleep(_HOLD_SECONDS)
                if not owners.launch_attempted(self.cluster, operation):
                    operation = self.journal.replace_operation("launch")
            if not owners.launch_attempted(self.cluster, operation):
                request = launch_request(operation, decode_initial_draft_receipt(self._receipt()),
                                         self.journal.receipt("publish"))
                self.journal.set_operation("launch-claimed", operation)
                self.operators.claim_launch(self._receipt(), operation, request)
        return self.operators.launch(operation)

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

    def step_assignment(self):
        self.ensure_registered()
        return self.operators.assign_character(self._creator(), self._receipt())

    def step_ingress(self):
        """Starting anything revokes, so the installation is observed and registered again afterwards."""
        self.cluster.start(*layout.INGRESS)
        return self.ensure_registered()

    def step_walk(self):
        self.ensure_registered()
        done = (self.folder / "walked").exists()
        tenant = decode_initial_draft_receipt(self._receipt())["tenantId"]
        grant = {"accountId": self._creator(), "tenantId": tenant,
                 "playableStateNamespaceId": self.journal.receipt("issuer")["playableStateNamespaceId"]}
        (self.folder / "walked").touch(mode=0o600)
        with serve_initial_account(self.cluster, self.keys, self.operators, self.journal, grant):
            return {"sessions": walking_proof(self.cluster, self.keys, self.restart_services, first_walk=not done)}

    # Operator commands

    def restart_services(self):
        """Stop and start every service on the same volumes, then register the new processes."""
        self.bind()
        self.cluster.stop(*reversed(layout.INGRESS))
        self.cluster.stop(layout.GAME_SESSION, *_TARGET_OWNERS, *_AUTHORING)
        self.cluster.start(*_AUTHORING)
        self.cluster.start(*_TARGET_OWNERS)
        self.cluster.start(layout.GAME_SESSION)
        self.cluster.start(*layout.INGRESS)
        return self.ensure_registered()

    def status(self):
        for name in STEPS:
            self._out(f"{name}: {self.journal.state(name) or 'NOT STARTED'}")
        known = self.journal.registration
        self._out("registration: " + ("none" if known is None else f"{known['state']} revision {known['revision']}"))


def reviewed_content():
    return json.loads((Path(__file__).parent / "school-and-forest.json").read_text(encoding="utf-8"))


def require_reviewed_content(draft):
    """The owner's exact Draft must hold the two reviewed rooms and the way between them, nothing else."""
    found, exits, rooms = {"rooms": [], "exits": []}, [], {}

    def revisions(node):
        if isinstance(node, dict):
            if "aggregateType" in node and "logicalRevisionId" in node:
                yield node
                return
            children = node.values()
        elif isinstance(node, list):
            children = node
        elif isinstance(node, str) and node.startswith("{"):
            children = [json.loads(node)]
        else:
            return
        for child in children:
            yield from revisions(child)

    names = []
    for row in revisions(json.loads(draft)):
        if "room" in row:
            rooms[row["aggregateId"]] = row["room"]["name"]
            found["rooms"].append({"name": row["room"]["name"], "description": row["room"]["description"]})
        elif "roomExit" in row:
            exits.append(row["roomExit"])
        else:
            names.append(next(row[kind]["name"] for kind in ("region", "zone") if kind in row))
    found["exits"] = [
        {"from": rooms[row["fromRoomId"]], "direction": row["direction"], "to": rooms[row["toRoomId"]]} for row in exits
    ]
    found["region"], found["zone"] = names if len(names) == 2 else (None, None)
    require(found == reviewed_content(), "The prepared Draft is not the reviewed school and forest")


def pinned_node_image():
    """The repository's own Kind node pin."""
    pins = dict(line.split("=", 1) for line in (layout.REPO / "config/workflow-tool-versions.env").read_text(
        encoding="utf-8").splitlines() if "=" in line and not line.startswith("#"))
    return f"kindest/node:{pins['KIND_NODE_IMAGE_VERSION']}@{pins['KIND_NODE_IMAGE_DIGEST']}"


def arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("install", "walk", "restart-services", "reregister", "status"))
    parser.add_argument("--folder", type=Path, required=True, help="owner-only folder outside every checkout")
    parser.add_argument("--kind", type=Path, help="absolute path of the kind program (first run)")
    parser.add_argument("--until", choices=STEPS, default="walk", help="stop after this step")
    parser.add_argument("--accept-creator-terms", action="store_true", help="consent as the tenant's creator")
    return parser.parse_args(argv)


def main(argv=None):
    options = arguments(argv)
    try:
        folder = private_folder(options.folder)
        with install_lock(folder):
            tool = FirstWalkInstall(folder, options)
            if options.command == "status":
                tool.status()
            elif options.command == "install":
                require(tool.journal.state("cluster") == "DONE" or options.kind, "The first run needs --kind")
                tool.install(options.until)
            elif options.command == "walk":
                require(tool.journal.state("ingress") == "DONE", "Finish the installation first")
                tool.install()
            elif options.command == "restart-services":
                require(tool.journal.state("ingress") == "DONE", "Finish the installation first")
                tool.restart_services()
            else:
                tool.bind()
                tool.ensure_registered()
    except (InterfaceMissing, OutcomeUnknown, RuntimeError, ValueError, subprocess.SubprocessError, OSError) as failure:
        # Never the command or its output: only what this tool itself wrote.
        text = str(failure) if isinstance(failure, (RuntimeError, ValueError)) else type(failure).__name__
        print(f"Stopped: {text}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
