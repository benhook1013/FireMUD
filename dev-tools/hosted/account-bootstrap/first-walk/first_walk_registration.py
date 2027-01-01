"""Observe the running installation and keep World's registration of it honest.

Any change revokes the registration first. Only a new observation, registered as a new artifact,
restores it.
"""

import json
import re
import time
from contextlib import contextmanager
from hashlib import sha256

import first_walk_layout as layout
from first_walk_cluster import wait_until
from first_walk_keys import OBSERVER
from first_walk_migration import disposition, storage_pins
from first_walk_operators import REGISTER_SECONDS, NotApplied
from first_walk_state import OutcomeUnknown
from first_walk_wire import canonical, digest
from kind_coordination_live_readback import expected_installed_configuration
from kind_coordination_tls import REDIS_ROOT
from kind_native_backing import require
from kind_smoke_legacy_migration import _DATABASE_DISPOSITION

_RESOURCES = layout.REPO / "services/game-session-service/src/main/resources"
_SCRIPTS = {
    "installedScript": "game-session-issuer-bootstrap-partition-build",
    "installedInitialScript": "game-session-account-admission-barrier-initial-open",
}
ISSUER_LAYOUT = {
    "schema": "firemud-first-walk-issuer-layout/v1", "layoutVersion": 1, "partitionCount": 1,
    "partitionCapacity": 128, "partitionMapping": "bindingRef/v1;sha256-u256-mod/v1",
}
# Everything the registration covers. Gateway and TCP Proxy start later and are refused in it.
_COVERED = (*layout.DATABASES, *layout.BACKING)
_REQUIRED = {
    "account-identity-tenant-capacity-admission": (layout.ACCOUNT,),
    "automation-publication": (layout.AUTOMATION,),
    "entity-roster-placement-read": (layout.ENTITY,),
    "game-design-authored-source": (layout.GAME_DESIGN,),
    "game-logic-canonical-look-move": (layout.GAME_LOGIC,),
    "game-session-canonical-move": (layout.GAME_SESSION,),
    "game-session-realm-pointer-admission": (layout.GAME_SESSION,),
    "game-session-region-timeline-lease": (layout.GAME_SESSION,),
    "postgres-owner-storage": ("postgres",),
    "redis-coordination-and-cache": layout.REDIS,
    "world-authored-topology-launch-location": (layout.WORLD,),
}
# Families whose store is read and must be empty: owner, and the count that proves it.
_EMPTY = {
    "actor-condition-expiry": (layout.ENTITY, "SELECT count(*) FROM actor_active_conditions;"),
    "legacy-numeric-move-pickup-queue": (layout.GAME_SESSION, (
        "SELECT (SELECT count(*) FROM gameplay_command WHERE completed_at IS NULL AND original_move_transition_id IS NULL)"
        " + (SELECT count(*) FROM game_session_pickup_barrier);")),
}
# Families nobody has proven empty. World accepts only these named gaps.
_GAPS = {
    "asset-manifest-store": ("ASSET_MANIFEST_STORE_UNPROVEN", "minio"),
    "automation-runtime": ("AUTOMATION_RUNTIME_STORE_UNPROVEN", layout.AUTOMATION),
    "logging-admin": ("LOGGING_ADMIN_STORE_UNPROVEN", "logging-admin-service"),
    "plugin-store": ("PLUGIN_STORE_UNPROVEN", layout.AUTOMATION),
    "recovery-controller": ("RECOVERY_CONTROLLER_STORE_UNPROVEN", "recovery-controller-service"),
    "social-guild": ("SOCIAL_GUILD_STORE_UNPROVEN", "social-groups-service"),
}


def _evidence(document):
    return digest(json.dumps(document, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode("ascii"))


def installed_scripts():
    """The checked-out scripts, which must be the ones their own descriptors name."""
    result = {}
    for field, name in _SCRIPTS.items():
        descriptor = (_RESOURCES / "redis/scripts" / f"{name}.json").read_bytes()
        script = sha256((_RESOURCES / json.loads(descriptor)["resourcePath"]).read_bytes()).hexdigest()
        require(json.loads(descriptor)["sha256"] == script, f"The {name} script differs from its descriptor")
        result[field] = {"descriptorSha256": sha256(descriptor).hexdigest(), "scriptSha256": script}
    return result


class RedisReader:
    """Reads as the metadata-only observer, or as another reader; the password goes through standard input."""

    def __init__(self, cluster, keys, member, user=OBSERVER):
        self._cluster, self._keys, self._member, self._user = cluster, keys, member, user

    def __call__(self, *command):
        return self._cluster.exec(
            self._member, "sh", "-ec", 'IFS= read -r REDISCLI_AUTH; export REDISCLI_AUTH; exec redis-cli --raw "$@"',
            "redis", "--no-auth-warning", "--tls", "--cacert", f"{REDIS_ROOT}/ca.crt", "--sni", self._member,
            "-h", "127.0.0.1", "-p", "6380", "--user", self._user, *command,
            body=self._keys.password(f"coord/{self._user}") + "\n",
        ).replace("\r", "").strip()

    def info(self, section):
        return dict(line.split(":", 1) for line in self("INFO", section).splitlines() if ":" in line)


def _redis_member(cluster, keys, base_config, member, row, pod, volume):
    read = RedisReader(cluster, keys, member)
    server, replication = read.info("server"), read.info("replication")
    files = keys.redis_files(member, base_config)
    names = ("ca.crt", "tls.crt", "users.acl", "redis.conf")
    hashes = cluster.exec(member, "sha256sum", *(f"{REDIS_ROOT}/{name}" for name in names)).split()[::2]
    require(hashes == [sha256(files[name]).hexdigest() for name in names], f"{member} runs with other inputs")
    require(re.fullmatch(r"[0-9a-f]{40}", server["run_id"]) is not None, f"{member} reported no exact run ID")
    owned = cluster.node_stat(member)[0]
    directory = ":".join(owned.split(":")[:2])
    require(owned.split(":")[2:4] == [str(layout.DATA_UID)] * 2, f"{member} storage has another owner")
    result = {
        "containerId": pod["status"]["containerStatuses"][0]["containerID"], "deploymentUid": row["uid"],
        "imageDigest": row["image"].rsplit("@", 1)[1], "nodeUid": cluster.scope.node_uid,
        "podUid": pod["metadata"]["uid"], "pvUid": volume["pvUid"], "pvcUid": volume["pvcUid"],
        "runId": server["run_id"], "tlsCaDigest": "sha256:" + hashes[0], "tlsPeerDigest": "sha256:" + hashes[1],
    }
    if member == "redis-cache":
        require(replication["role"] == "master" and replication["connected_slaves"] == "0", "The cache has another role")
        return {**result, "role": "CACHE", "nodePathIdentity": directory}
    primary = member == "redis-coord"
    require(
        (replication["role"], replication.get("connected_slaves")) == ("master", "1") if primary
        else (replication["role"], replication.get("master_host"), replication.get("master_link_status"))
        == ("slave", "redis-coord", "up"),
        f"{member} is not in its replicated role",
    )
    expected = dict(expected_installed_configuration())
    lines = read("CONFIG", "GET", *expected).split("\n")
    require(len(lines) == 2 * len(expected) or lines[-1:] == ["save"], f"{member} configuration is incomplete")
    observed = dict(zip(lines[::2], [*lines[1::2], ""], strict=False))
    require(observed == expected, f"{member} runs another configuration")
    aof = cluster.exec(member, "sha256sum", "/data/appendonlydir/appendonly.aof.manifest").split()[0]
    return {
        **result, "role": "PRIMARY" if primary else "REPLICA", "nodePathIdentity": owned,
        "storageDirectoryIdentity": directory,
        "aofDirectoryIdentity": cluster.node_stat(f"{member}/appendonlydir", style="%d:%i")[0],
        "aofDigest": "sha256:" + aof, "aclDigest": "sha256:" + hashes[2],
        "configDigest": _evidence(observed), "coordOpsRoAclDigest": digest(read("ACL", "GETUSER", "coord_ops_ro").encode()),
        "deploymentGeneration": row["deploymentGeneration"], "redisVersion": server["redis_version"],
        "redisBuildId": server["redis_build_id"],
    }


def processes(cluster):
    """Which process each registered workload runs as, in one cheap read."""
    return sorted(
        (pod["metadata"]["labels"]["app"], pod["metadata"]["uid"], status.get("containerID"))
        for pod in cluster.items("pods") if pod["metadata"].get("labels", {}).get("app") in _COVERED
        for status in pod["status"].get("containerStatuses", ()))


def observe(cluster, keys, base_config, *, installation_id, artifact_id):
    """Build the canonical artifact from live reads only. Two equal passes, so nothing was moving."""
    first = _observe_once(cluster, keys, base_config)
    require(first == _observe_once(cluster, keys, base_config), "The installation changed while it was observed")
    artifact = canonical({**first, "installationId": installation_id, "artifactId": artifact_id})
    return artifact, digest(artifact)


def _observe_once(cluster, keys, base_config):
    pairs = {name: cluster.pod_of(name) for name in _COVERED}
    volumes = storage_pins(cluster)
    rows = {}
    for name, (live, _) in pairs.items():
        (container,) = live["spec"]["template"]["spec"]["containers"]
        rows[name] = {
            "name": name, "container": container["name"], "uid": live["metadata"]["uid"],
            "deploymentGeneration": live["metadata"]["generation"], "image": container["image"],
            "specDigest": _evidence(live["spec"]),
        }
    pods = {
        name: {"podUid": pod["metadata"]["uid"], "containerId": pod["status"]["containerStatuses"][0]["containerID"],
               "deploymentUid": rows[name]["uid"], "imageDigest": rows[name]["image"].rsplit("@", 1)[1]}
        for name, (_, pod) in pairs.items()
    }
    migrations = {
        service: cluster.sql(database, (
            f"SELECT json_build_array(count(*), max(installed_rank), bool_and(success)) "
            f"FROM flyway_schema_history_{database};"))
        for service, database in layout.DATABASES.items()
    }
    legacy = cluster.sql("game_session_service", _DATABASE_DISPOSITION)
    system, oid = legacy.split("|")[:2]
    require(legacy == disposition(system, oid), "Game Session's legacy cohort is not VERIFIED")
    live_names = sorted(row["metadata"]["name"] for row in cluster.items("deployments"))
    require(live_names == sorted((*layout.SERVICES, *layout.BACKING)), "The namespace holds another workload")
    redis = {
        name: _redis_member(cluster, keys, base_config, name, rows[name], pairs[name][1], volumes[name])
        for name in layout.REDIS
    }
    owners = {
        name: {"deployment": rows[name], "process": pods[name], "migrations": migrations.get(name),
               "volume": volumes.get(name), "redis": redis.get(name)}
        for name in _COVERED
    }
    scope = {"clusterUid": cluster.cluster_uid, "namespace": layout.NAMESPACE, "namespaceUid": cluster.namespace_uid,
             "generation": layout.GENERATION}
    return {
        "schema": "firemud-first-walk-installation/v1", "environment": "local-dev", **scope,
        "deployments": [rows[name] for name in sorted(rows)],
        "families": _families(cluster, owners, live_names),
        "worldProcess": pods[layout.WORLD],
        "issuerCohort": {
            "schema": "firemud-first-walk-issuer-cohort/v1", "issuerId": "firemud-account-service", "scope": scope,
            "layout": ISSUER_LAYOUT, "gameSession": pods[layout.GAME_SESSION], **installed_scripts(),
            "legacyOwnerEvidenceDigests": [_evidence({"disposition": legacy, "volume": volumes["postgres"]})],
            "redis": redis, "sourceObservationDigest": _evidence(owners),
        },
    }


def _families(cluster, owners, live_names):
    result = [
        {"familyId": family, "state": "REQUIRED", "ownerEvidenceDigest": _evidence({name: owners[name] for name in names})}
        for family, names in _REQUIRED.items()
    ]
    for family, (owner, statement) in _EMPTY.items():
        require(cluster.sql(layout.DATABASES[owner], statement) == "0", f"{family} is not empty")
        result.append({
            "familyId": family, "state": "NOT_PARTICIPATING", "storeState": "EMPTY",
            "storeEvidenceDigest": _evidence({"statement": statement, "rows": 0}), "writerState": "OFF",
            "writerEvidenceDigest": _evidence(owners[owner]["deployment"]),
        })
    for family, (gap, writer) in _GAPS.items():
        absent = writer not in owners
        require(not absent or writer not in live_names, f"{writer} must not be installed")
        result.append({
            "familyId": family, "state": "NOT_PARTICIPATING", "storeState": "UNPROVEN_GAP", "gapId": gap,
            "writerState": "ABSENT" if absent else "OFF",
            "writerEvidenceDigest": _evidence(live_names if absent else owners[writer]["deployment"]),
        })
    return sorted(result, key=lambda row: row["familyId"])


class Registration:
    """The journal's copy says what to undo; World's own answer decides."""

    def __init__(self, cluster, operators, journal, *, sleep=time.sleep):
        self.cluster, self.operators, self.journal, self._sleep = cluster, operators, journal, sleep
        self._revoking = False

    def _keep(self, found):
        self.journal.registration = None if found is None else {
            "revision": found["revision"], "digest": found["digest"],
            "state": "REVOKED" if found["revoked"] else "ACTIVE",
        }

    def _world_pods(self, *, deleted=True):
        return [pod for pod in self.cluster.items("pods", f"app={layout.WORLD}")
                if deleted or not pod["metadata"].get("deletionTimestamp")]

    def _settle(self, sent_digest):
        """A registration without a reply may still be on its way. World starts none after its call's deadline and runs
        registrations and revocations one at a time, so after the wait its answer to this revocation is final."""
        self._sleep(REGISTER_SECONDS + 10)
        try:
            self.operators.revoke(1, sent_digest)
        except NotApplied:
            pass  # World's final answer: there is no such registration with that revision.
        return self.operators.read_registration(sent_digest) or self.operators.read_registration()

    @contextmanager
    def everything_stops(self):
        """For the one change that stops World before anything else, also when World can't answer any more."""
        self._revoking = True
        try:
            yield
        finally:
            self._revoking = False

    def revoke_before_change(self):
        """Runs before every cluster change. Cheap when World says nothing is registered."""
        known = self.journal.registration
        if self._revoking or known is None or known["state"] == "REVOKED":
            return
        # A Pod that is being deleted may still serve, so it counts until it is gone.
        wait_until(lambda: not self._world_pods() or self._world_pods(deleted=False), 120, "the old World Pod to end")
        if not self._world_pods():
            # The registration names a World process that no longer exists, so World serves nothing under it.
            return
        self._revoking = True
        try:
            latest = self.operators.read_registration()
            if known["state"] == "SENT" and (latest is None or latest["digest"] != known["digest"]):
                latest = self._settle(known["digest"])
                if latest is None:
                    self._keep(None)
                    return
            require(latest is not None, "World lost its registration history")
            if not latest["revoked"]:
                try:
                    self.operators.revoke(latest["revision"], latest["digest"])
                except OutcomeUnknown:
                    pass  # Read back below.
                latest = self.operators.read_registration(latest["digest"])
                require(latest is not None and latest["revoked"], "World still serves the old registration; nothing changed")
            self._keep(latest)
        finally:
            self._revoking = False

    def register(self, artifact, artifact_digest):
        latest = self.operators.read_registration()
        if latest is not None and latest["digest"] == artifact_digest:
            require(not latest["revoked"], "This artifact was revoked; observe again and register a new one")
        else:
            require(latest is None or latest["revoked"], "Another registration is still active")
            # Written first, so that a crash after this point still revokes before the next change.
            self.journal.registration = {"revision": 0, "digest": artifact_digest, "state": "SENT"}
            try:
                self.operators.register(artifact)
            except OutcomeUnknown:
                pass  # Read back below.
            latest = self.operators.read_registration(artifact_digest)
            if latest is None:
                raise OutcomeUnknown("World does not show the new registration; run the same command again")
            require(latest["artifact"] == artifact and not latest["revoked"], "World holds another registration")
        self._keep(latest)
        return {"revision": latest["revision"], "digest": latest["digest"]}
