"""Which Coordination Redis Account may rely on while it creates a tenant.

The binding ID follows the retained volumes and stays the same. A new Redis process gets a higher
fence. The exclusive lock waits for existing Account transactions. If the installer loses its SQL
session during publication, Account still rejects the old file because it names another Redis run.
Reapplying the same run and fence after an interrupted mount changes no qualification.
"""

import json
import re
import time

import first_walk_layout as layout
from first_walk_attestor import storage_digest
from first_walk_migration import storage_pins
from first_walk_registration import RedisReader
from first_walk_wire import canonical
from kind_coordination_ops_policy import OPS_PRINCIPAL
from kind_coordination_tls import REPLICA_HOST, installed_issuer_partition_key
from kind_native_backing import require

NAME = "playable-dev-coordination"
_MOUNTED = "/run/firemud/first-walk/coordination-binding/binding.json"
_LOCK = "firemud-first-walk-account-coordination/"
# Every PLAY and every leaving gives the list of admitted players a new revision, in both stores.
_REVISION_FIELD = "!issuer-partition-mutation-revision/v1"
_REVISIONS = """SELECT concat_ws(' ', head.current_revision, change.successor_revision)
    FROM game_session_canonical_issuer_partition_mutation_head head
    LEFT JOIN game_session_canonical_issuer_partition_mutation change ON change.mutation_id = head.pending_mutation_id
    WHERE head.partition_id = 0;"""
_UUID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")


class CoordinationLost(RuntimeError):
    """Coordination Redis is empty, or from another moment than PostgreSQL. Only a backup of both helps."""


def _live(cluster, keys):
    volumes, members, run_id = storage_pins(cluster), [], None
    for name, role in (("redis-coord", "PRIMARY"), (REPLICA_HOST, "REPLICA")):
        server = RedisReader(cluster, keys, name).info("server")
        run_id = run_id or server["run_id"]
        members.append({
            "role": role, "nodeUid": cluster.scope.node_uid, **volumes[name],
            "redisBuildId": server["redis_build_id"], "redisVersion": server["redis_version"]})
    require(re.fullmatch(r"[0-9a-f]{40}", run_id) is not None, "redis-coord reported no exact run ID")
    return storage_digest(cluster.namespace_uid, members), run_id


def _config(binding_id, fence, run_id):
    binding = {"schema": "firemud-first-walk-coordination-binding/v1", "bindingId": binding_id, "fence": fence,
               "primaryRunId": run_id}
    return {"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": NAME, "namespace": layout.NAMESPACE},
            "data": {"bindingId": binding_id, "binding.json": canonical(binding).decode("ascii")}}


def refresh(cluster, keys, wait):
    """Write the binding of the live primary. Unchanged facts change nothing."""
    binding_id, run_id = _live(cluster, keys)
    found = cluster.find("configmap", NAME)
    if found is None:
        cluster.apply([_config(binding_id, 1, run_id)])
        return {"bindingId": binding_id, "fence": 1}
    held = json.loads(found["data"]["binding.json"])
    require(held["bindingId"] == binding_id == found["data"]["bindingId"],
            "Coordination Redis has other volumes, scripts or another version than this installation started with. "
            "Nothing was changed; Account's earlier evidence does not cover it")
    fence = held["fence"] + (held["primaryRunId"] != run_id)
    wanted = _config(binding_id, fence, run_id)

    def seen():
        return cluster.exec(layout.ACCOUNT, "cat", _MOUNTED).strip() == wanted["data"]["binding.json"]

    # An earlier run may have been cut off after it wrote the binding and before Account's file showed it.
    if fence == held["fence"] and (not cluster.running(layout.ACCOUNT) or seen()):
        return {"bindingId": binding_id, "fence": fence}
    with cluster.locked_session(layout.DATABASES[layout.ACCOUNT], _LOCK + binding_id):
        cluster.apply([wanted])
        if cluster.running(layout.ACCOUNT):
            wait(seen, 180, "Account to see the new Coordination binding")
    return {"bindingId": binding_id, "fence": fence}


def require_whole(cluster, keys, *, tries=10, sleep=time.sleep):
    """Whether Coordination Redis still holds what PostgreSQL says was written to it.

    PostgreSQL notes a change first, then Redis gets it, then PostgreSQL confirms it. So Redis may have the confirmed
    revision or the noted one. Players may come and go meanwhile, so an answer counts only if PostgreSQL still says
    the same afterwards.

    Moves need no check of their own: commands, results and positions are only in PostgreSQL. Redis holds just the
    region's short lease, and an older one grants nothing, because PostgreSQL decides who owns the region.
    """
    redis = RedisReader(cluster, keys, "redis-coord", OPS_PRINCIPAL)
    for turn in range(tries):
        if turn:
            sleep(1)
        known = cluster.sql(layout.DATABASES[layout.GAME_SESSION], _REVISIONS)
        held = redis("HGET", installed_issuer_partition_key(), _REVISION_FIELD)
        require(not held or _UUID.fullmatch(held), "Coordination Redis can't be read, so its data was not checked")
        if known != cluster.sql(layout.DATABASES[layout.GAME_SESSION], _REVISIONS):
            continue
        if held and held in known.split():
            return
        raise CoordinationLost(
            "Coordination Redis has lost data, or is from another moment than PostgreSQL. Nobody can play on it. "
            "Keep the older backups, and restore the last good one with `restore --from DIR`")
    raise RuntimeError("Players came and went all the time, so Coordination Redis's data was not checked. Try again")
