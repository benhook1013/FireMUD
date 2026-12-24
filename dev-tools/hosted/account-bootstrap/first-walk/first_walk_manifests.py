"""The checked-in overlay with this installation's exact images. It starts nothing."""

import json

import first_walk_layout as layout
from first_walk_keys import config_map, require_private_custody
from first_walk_wire import digest
from kind_native_backing import require

_WORKLOADS = {*layout.SERVICES, *layout.BACKING}
_KINDS = {"ConfigMap", "Deployment", "Ingress", "Namespace", "NetworkPolicy", "PersistentVolume",
          "PersistentVolumeClaim", "PodDisruptionBudget", "Service", "ServiceAccount", "StorageClass"}


def deployments(objects):
    return {row["metadata"]["name"]: row for row in objects if row["kind"] == "Deployment"}


def pinned_overlay(objects, images):
    """Set each exact image and refuse anything that could run, escape or share a key."""
    rows = deployments(objects)
    require(set(rows) == _WORKLOADS, "The overlay must hold exactly the first walk's workloads")
    require({row["kind"] for row in objects} <= _KINDS, "The overlay holds an unexpected kind of object")
    for row in objects:
        require(row["metadata"].get("namespace", layout.NAMESPACE) == layout.NAMESPACE,
                "The overlay reaches outside playable-dev")
        require(row["kind"] != "Service" or row["spec"].get("type", "ClusterIP") == "ClusterIP",
                "Nothing in the first walk may be exposed outside the cluster")
    for name, row in rows.items():
        spec = row["spec"]["template"]["spec"]
        (container,) = spec["containers"]
        require(row["spec"]["replicas"] == 0 and row["spec"]["strategy"] == {"type": "Recreate"}
                and container["name"] == name and not spec.get("initContainers"),
                f"{name} must be one container that starts at zero replicas")
        container["image"] = images[name]
        container["imagePullPolicy"] = "Never"
    require_private_custody(rows.values())
    return objects


def scope_config(cluster):
    return config_map("playable-dev-scope", {
        "clusterUid": cluster.cluster_uid, "namespaceUid": cluster.namespace_uid, "generation": layout.GENERATION,
    })


def target_config(raw):
    return config_map("playable-dev-target", {"target.json": raw.decode("ascii"), "sha256": digest(raw)[7:]})


def world_identity_patch(world):
    """World checks its own Deployment UID and image, which exist only after it was created."""
    container = world["spec"]["template"]["spec"]["containers"][0]
    return json.dumps({"spec": {"template": {"spec": {"containers": [{
        "name": layout.WORLD,
        "env": [
            {"name": "FIREMUD_FIRST_WALK_WORLD_DEPLOYMENT_UID", "value": world["metadata"]["uid"]},
            {"name": "FIREMUD_FIRST_WALK_WORLD_IMAGE", "value": container["image"]},
        ],
    }]}}}})
