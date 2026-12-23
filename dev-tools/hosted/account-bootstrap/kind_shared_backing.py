"""Closed static local backing declarations for the disposable fixture."""

from kind_application_inputs import valid_kind_namespace, valid_kind_node_name

NAMES = ("authored-world-source", "pre-v1-jwt-secret", "pre-v1-jwks-projection")
# The Account image uses 999 for firemud. Keep the disposable signer reader distinct.
ACCOUNT_SIGNER_READER_GID = 27001
CATALOG_OUTPUT_CLAIM = "runtime-catalog-output"
COORDINATION_HOLD_CLAIM = "initial-login-coordination-hold"
COORDINATION_DATA_CLAIMS = ("redis-coord-data", "redis-coord-replica-data")
ACTOR_CAPABILITY_CLAIM = "fixture-actor-owner"
ENTITY_WRITER_CLAIM = "fixture-entity-writer"


def declarations(namespace, node, *, catalog_output=False, coordination_hold=False, coordination_data=False,
                 actor_assignment=False):
    """The installer, not any Pod, owns provisioning of these node-local paths."""
    if not valid_kind_namespace(namespace) or not valid_kind_node_name(node):
        raise ValueError("exact fixture namespace and node required")
    if type(catalog_output) is not bool or (catalog_output and namespace != "dev"):
        raise ValueError("Catalog output requires explicit opt-in for the disposable dev namespace")
    if type(coordination_hold) is not bool or (coordination_hold and namespace != "dev"):
        raise ValueError("Coordination hold backing requires the exact disposable dev namespace")
    if type(coordination_data) is not bool or (coordination_data and namespace != "dev"):
        raise ValueError("Coordination data backing requires the exact disposable dev namespace")
    if type(actor_assignment) is not bool or (actor_assignment and namespace != "dev"):
        raise ValueError("Actor assignment backing requires the exact disposable dev namespace")
    result = []
    names = (*NAMES, CATALOG_OUTPUT_CLAIM) if catalog_output else NAMES
    if coordination_hold:
        names = (*names, COORDINATION_HOLD_CLAIM)
    if coordination_data:
        names = (*names, *COORDINATION_DATA_CLAIMS)
    if actor_assignment:
        names = (*names, ACTOR_CAPABILITY_CLAIM, ENTITY_WRITER_CLAIM)
    for name in names:
        pv = f"{namespace}-{name}"
        path = f"/var/lib/firemud-fixture/{namespace}/{name}"
        common = {"storageClassName": "firemud-fixture-static", "accessModes": ["ReadWriteOnce"],
                  "volumeMode": "Filesystem"}
        result.append((
            {"apiVersion": "v1", "kind": "PersistentVolume", "metadata": {"name": pv}, "spec": {
                **common, "capacity": {"storage": "1Gi"}, "persistentVolumeReclaimPolicy": "Retain",
                "claimRef": {"namespace": namespace, "name": name}, "local": {"path": path},
                "nodeAffinity": {"required": {"nodeSelectorTerms": [{"matchExpressions": [
                    {"key": "kubernetes.io/hostname", "operator": "In", "values": [node]},
                ]}]}},
            }},
            {"apiVersion": "v1", "kind": "PersistentVolumeClaim",
             "metadata": {"namespace": namespace, "name": name}, "spec": {
                **common, "volumeName": pv, "resources": {"requests": {"storage": "1Gi"}},
            }},
        ))
    return result


def verify(namespace, node, node_uid, pvs, claims, owned_backing, *, catalog_output=False, coordination_hold=False, coordination_data=False):
    """Require live Kubernetes readback and an independent retained node witness.

    owned_backing(path) returns (node_uid, backing_identity) only when the
    installation owner already has exclusive custody of that directory.
    Merely inspecting the path or guessing from Kubernetes labels is invalid.
    """
    roster = declarations(
        namespace, node, catalog_output=catalog_output, coordination_hold=coordination_hold,
        coordination_data=coordination_data,
    )
    pv_by_name = {entry["metadata"]["name"]: entry for entry in pvs}
    claim_by_name = {entry["metadata"]["name"]: entry for entry in claims}
    if len(pvs) != len(roster) or len(claims) != len(roster) or not node_uid:
        raise ValueError("closed backing roster required")
    identities = set()
    result = {}
    for pv, claim in roster:
        name = claim["metadata"]["name"]
        pv_live = pv_by_name[pv["metadata"]["name"]]
        claim_live = claim_by_name[name]
        pv_uid, claim_uid = pv_live["metadata"]["uid"], claim_live["metadata"]["uid"]
        expected = pv["spec"]
        live = pv_live["spec"]
        ref = live["claimRef"]
        if (not pv_uid or not claim_uid or claim_live["metadata"].get("namespace") != namespace
                or pv_live.get("status", {}).get("phase") != "Bound"
                or claim_live.get("status", {}).get("phase") != "Bound"
                or any(x["metadata"].get("deletionTimestamp") for x in (pv_live, claim_live))
                or live.keys() != expected.keys()
                or any(live.get(key) != expected[key] for key in expected if key != "claimRef")
                or any(claim_live["spec"].get(key) != value for key, value in claim["spec"].items())
                or ref.get("name") != name or ref.get("namespace") != namespace or ref.get("uid") != claim_uid):
            raise ValueError("static backing claim or location differs")
        held_node, directory = owned_backing(expected["local"]["path"])
        if held_node != node_uid or not directory or directory in identities:
            raise ValueError("distinct backing on the held node required")
        identities.add(directory)
        result[name] = (pv_uid, claim_uid, node_uid, directory)
    return result
