"""The checked-in overlay with this installation's exact images. It starts nothing."""

import json

import first_walk_layout as layout
from first_walk_keys import config_map, require_private_custody, secret_references
from first_walk_wire import digest
from kind_native_backing import require

_WORKLOADS = {*layout.SERVICES, *layout.BACKING}
_KINDS = {"ClusterRole", "ClusterRoleBinding", "ConfigMap", "Deployment", "Ingress", "Namespace", "NetworkPolicy",
          "PersistentVolume", "PersistentVolumeClaim", "PodDisruptionBudget", "Role", "RoleBinding", "Service",
          "ServiceAccount", "StorageClass"}
_API_USERS = {layout.ACCOUNT, layout.MATERIALIZER}
_PROTECTED_FILES = "protected-files"  # Account's only helper: it copies trust files, never a signing key.


def deployments(objects):
    return {row["metadata"]["name"]: row for row in objects if row["kind"] == "Deployment"}


def _helper_secrets(spec, helper):
    """Every Secret that one helper container itself can read. A mount names a volume, and only that names a Secret."""
    mounted = {mount["name"] for mount in helper.get("volumeMounts", ())}
    volumes = [volume for volume in spec.get("volumes", ()) if volume["name"] in mounted]
    return secret_references({"spec": {"template": {"spec": {"volumes": volumes, "containers": [helper]}}}})


def pinned_overlay(objects, images, owner_uid):
    """Set each exact image and Game Session's user, and refuse anything that could run, escape or share a key."""
    require(owner_uid != 0, "Game Session must not run as root")
    rows = deployments(objects)
    require(set(rows) == _WORKLOADS, "The overlay must hold exactly the first walk's workloads")
    require({row["kind"] for row in objects} <= _KINDS, "The overlay holds an unexpected kind of object")
    for row in objects:
        require(row["metadata"].get("namespace", layout.NAMESPACE) == layout.NAMESPACE,
                "The overlay reaches outside playable-dev")
        require(row["kind"] != "Service" or row["spec"].get("type", "ClusterIP") == "ClusterIP",
                "Nothing in the first walk may be exposed outside the cluster")
        if row["kind"].endswith("RoleBinding"):
            require(all(subject["kind"] == "ServiceAccount" and subject["namespace"] == layout.NAMESPACE
                        and subject["name"] in _API_USERS for subject in row["subjects"]),
                    "Only Account and the signer materializer may use the Kubernetes API")
    for name, row in rows.items():
        spec = row["spec"]["template"]["spec"]
        (container,) = spec["containers"]
        require(row["spec"]["replicas"] == 0 and row["spec"]["strategy"] == {"type": "Recreate"}
                and container["name"] == name,
                f"{name} must be one container that starts at zero replicas")
        helpers = spec.get("initContainers") or []
        require([helper["name"] for helper in helpers] == ([_PROTECTED_FILES] if name == layout.ACCOUNT else [])
                and not any(layout.SIGNER_SECRET in _helper_secrets(spec, helper) for helper in helpers),
                f"{name} has an unexpected helper container")
        for helper in helpers:
            helper.update(image=images[name], imagePullPolicy="Never")
        container["image"] = images[name]
        container["imagePullPolicy"] = "Never"
        if name == layout.GAME_SESSION:
            # It shares the private folder with this tool, and both refuse a folder of anyone else.
            container["securityContext"]["runAsUser"] = owner_uid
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
