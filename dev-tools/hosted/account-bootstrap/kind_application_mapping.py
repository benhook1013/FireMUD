"""Map the held-LOGIN Compose inventory to an offline kind workload plan."""

from pathlib import PurePosixPath


def map_workloads(inventory: dict, images: dict[str, str]) -> dict:
    """Preserve authored workload and mount coverage using caller-bound image pins."""
    rendered = inventory["renderedInventory"]
    declarations = inventory["workloadDeclarations"]
    if rendered["workloads"].keys() != declarations.keys() or images.keys() != declarations.keys():
        raise ValueError("Rendered workloads, declarations and image pins must have identical keys")
    if set(rendered["resourceKinds"]) != {"networks", "services", "volumes"}:
        raise ValueError("Unsupported Compose resource kinds in the held-LOGIN inventory")
    if rendered["networks"] != ["default"]:
        raise ValueError("The held-LOGIN inventory only establishes default network membership")

    volumes = {}
    workloads = {}
    for name, workload in sorted(rendered["workloads"].items()):
        declaration = declarations[name]
        if any(not _is_relative_source(source) for source in workload["envFiles"]):
            raise ValueError(f"Unsupported env-file source for {name}")
        workloads[name] = {
            "kind": "Pod",
            "restartPolicy": "Never",
            "automountServiceAccountToken": False,
            "controller": None,
            "dockerAccess": False,
            "image": images[name],
            "environmentKeys": list(workload["environmentKeys"]),
            "envFiles": [{"kind": "ProjectedInput", "source": source} for source in workload["envFiles"]],
            "mounts": [_map_mount(name, mount, rendered["volumes"], volumes) for mount in workload["mounts"]],
            "networks": ["default"],
            "sourceEvidence": list(declaration["sourceEvidence"]),
            "responsibility": declaration["responsibility"],
            "composeConfigFields": list(workload["configFields"]),
        }

    for volume in volumes.values():
        if volume["sourceKind"] == "volume" or volume["writers"]:
            volume["kind"] = "IsolatedRunStorage"
        else:
            volume["kind"] = "ProjectedInput"

    return {
        "workloads": workloads,
        "volumes": volumes,
        "composeFiles": list(inventory["composeFiles"]),
        "networks": list(rendered["networks"]),
        "namedVolumeSources": list(rendered["volumes"]),
        "inputEvidence": dict(inventory["inputEvidence"]),
        "retainedGaps": [
            "Resolve effective environment values, env-file bytes and projected input payloads.",
            "Select portable backing, mount layout and access semantics for the referenced volumes.",
            "Translate command, user, startup, health, resource and network settings from Compose.",
            "Obtain owner-family and cleanup declarations, actual migration history, runtime identities and protected installation evidence.",
        ],
    }


def _map_mount(name, mount, named_volumes, volumes):
    source_kind, source, target, mode = mount
    if mode not in {"ro", "rw"}:
        raise ValueError(f"Unsupported mount mode for {name}: {mode}")
    if source_kind == "volume" and source in named_volumes:
        reference = f"volume:{source}"
    elif source_kind == "bind" and _is_relative_source(source):
        reference = source
    else:
        raise ValueError(f"Unsupported mount source for {name}: {source}")

    volume = volumes.setdefault(
        reference,
        {
            "sourceKind": source_kind,
            "source": source,
            "backing": None,
            "readers": [],
            "writers": [],
        },
    )
    read_only = mode == "ro"
    participants = volume["readers" if read_only else "writers"]
    if name not in participants:
        participants.append(name)

    return {"volumeRef": reference, "target": target, "readOnly": read_only}


def _is_relative_source(source):
    origin, _, path = source.partition(":")
    relative_path = PurePosixPath(path)
    return (
        origin in {"repo", "run"} and bool(path) and not relative_path.is_absolute() and ".." not in relative_path.parts
    )
