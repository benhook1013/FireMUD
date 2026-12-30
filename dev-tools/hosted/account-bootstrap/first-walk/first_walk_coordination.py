"""Which Coordination Redis Account may rely on while it creates a tenant.

The binding ID follows the retained volumes and stays the same. A new Redis process gets a higher
fence. The exclusive lock waits for existing Account transactions. If the installer loses its SQL
session during publication, Account still rejects the old file because it names another Redis run.
Reapplying the same run and fence after an interrupted mount changes no qualification.
"""

import json
import re

import first_walk_layout as layout
from first_walk_attestor import storage_digest
from first_walk_migration import storage_pins
from first_walk_registration import RedisReader
from first_walk_wire import canonical
from kind_coordination_tls import REPLICA_HOST
from kind_native_backing import require

NAME = "playable-dev-coordination"
_MOUNTED = "/run/firemud/first-walk/coordination-binding/binding.json"
_LOCK = "firemud-first-walk-account-coordination/"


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
