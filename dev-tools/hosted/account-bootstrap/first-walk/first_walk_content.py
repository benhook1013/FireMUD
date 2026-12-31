"""The world this installation publishes: one built content file, copied into the private folder.

The text may be private, so nothing here prints or records any of it. Account checks the content
itself and answers with the broken rule and the entry's key.
"""

import json
import os
import subprocess
import tempfile
from collections import namedtuple
from hashlib import sha256
from pathlib import Path
from uuid import UUID

import first_walk_layout as layout
from first_walk_wire import digest
from kind_native_backing import require, write_private

EXAMPLE = Path(__file__).parent / "example-world.json"
_COPY = "world-content.json"
_FILE_BYTES = 256 * 1024
_PARTS = ("start", "zones", "rooms", "topics")

# The walking proof's own way: from the starting room to a room beside it, and back.
Route = namedtuple("Route", "start direction far back")
_BACK = {"north": "south", "east": "west", "up": "down"}
_BACK.update({there: here for here, there in tuple(_BACK.items())})


def _file(path):
    try:
        return path.read_bytes()
    except OSError:
        raise RuntimeError(f"The world content file {path} can't be read") from None


def retain(folder, path):
    """Copy the file once. A later run no longer needs it. Returns only what identifies it."""
    copy = folder / _COPY
    # Never fall back to the example after another world was chosen here.
    require(path or not copy.exists(), "Name the world to publish again with --world-content")
    path = Path(path or EXAMPLE).absolute()
    raw = _file(path)
    require(len(raw) <= _FILE_BYTES, f"{path} is larger than 256 KiB")
    try:
        content = json.loads(raw.decode("utf-8"))
    except ValueError:
        raise RuntimeError(f"{path} is not UTF-8 JSON") from None
    require(isinstance(content, dict) and all(part in content for part in _PARTS),
            f"{path} is not a built world content file: it needs {', '.join(_PARTS)}")
    try:
        route(raw)
    except (AttributeError, KeyError, TypeError):
        raise RuntimeError(f"{path} is not a built world content file: a room or its exits can't be read") from None
    # Keep the previous content available until the private replacement is complete.
    # The existing writer still exclusively creates and flushes the staged file.
    with tempfile.TemporaryDirectory(prefix=".world-content-", dir=folder) as staged:
        replacement = Path(staged) / _COPY
        write_private(replacement, raw)
        os.replace(replacement, copy)
    return {"sha256": digest(raw), "commit": _commit(path, raw), "file": str(path)}


def _commit(path, raw):
    """The commit that holds exactly these bytes, or None."""
    def git(*command):
        return subprocess.run(["git", "-C", str(path.parent), *command], capture_output=True, check=False)

    head = git("rev-parse", "HEAD")
    if head.returncode or git("ls-files", "--error-unmatch", "--", path.name).returncode:
        return None
    if git("status", "--porcelain", "--", path.name).stdout.strip():
        return None
    revision = head.stdout.decode("ascii").strip()
    # A clean Git status can still hide line-ending normalization. Compare
    # the exact bytes captured by retain against the pinned commit's blob.
    committed = git("cat-file", "blob", f"{revision}:./{path.name}")
    if committed.returncode or committed.stdout != raw:
        return None
    return revision


def require_retained(path, retained):
    """A later run may name the same file again, but can't change the world with another."""
    require(digest(_file(Path(path))) == retained["sha256"],
            f"{path} is not the world this installation was given on its first run. Nothing was changed")


def read(folder, retained):
    raw = (folder / _COPY).read_bytes()
    require(digest(raw) == retained["sha256"], "The retained world content was changed")
    return raw


def route(raw):
    """The first way out of the starting room whose room has another name, because LOOK shows only names."""
    content = json.loads(raw)
    rooms = content["rooms"]
    start = rooms[content["start"]]
    for direction, target in sorted(start["exits"].items()):
        if rooms[target]["name"] != start["name"]:
            return Route(start["name"], direction.upper(), rooms[target]["name"], _BACK[direction].upper())
    raise RuntimeError("The starting room needs a way to a room with another name for the walking proof")


def topics(raw):
    """Each HELP topic's key and title."""
    return {key: topic["title"] for key, topic in json.loads(raw)["topics"].items()}


def place_id(tenant, kind, key):
    """PlayableDevWorldInput.placeId: a version 8 UUID for the permanent key, independent of display text."""
    identity = "playable-dev-authored-place/v1\n" + kind + "\n" + tenant + "\n" + key
    raw = bytearray(sha256(identity.encode("ascii")).digest()[:16])
    raw[6] = (raw[6] & 0x0f) | 0x80
    raw[8] = (raw[8] & 0x3f) | 0x80
    return str(UUID(bytes=bytes(raw)))


def _authored(content):
    """WorldContent's projection after Account has validated the file."""
    selected = {key: content[key] for key in _PARTS}
    selected["rooms"] = {key: {field: room[field] for field in ("zone", "name", "description", "exits")}
                         for key, room in content["rooms"].items()}
    return selected


def _places(content, tenant):
    region = place_id(tenant, "region", "region")
    places = {region: ("REGION", "region", {"name": layout.WORLD_NAME})}
    for key, name in content["zones"].items():
        places[place_id(tenant, "zone", key)] = ("ZONE", "zone", {"regionId": region, "name": name})
    for key, room in content["rooms"].items():
        origin = place_id(tenant, "room", key)
        places[origin] = ("ROOM", "room", {"zoneId": place_id(tenant, "zone", room["zone"]),
                                           "name": room["name"], "description": room["description"]})
        for direction, target in room["exits"].items():
            exit_id = place_id(tenant, "exit", key + "/" + direction)
            places[exit_id] = ("ROOM_EXIT", "roomExit", {"fromRoomId": origin, "direction": direction.upper(),
                                                       "toRoomId": place_id(tenant, "room", target)})
    return places


def _matches(binding, content):
    """Only revision payloads and template configJson contain encoded documents. Prose is always text."""
    tenant = binding["canonicalTenantId"]
    start = {"tenantId": tenant, "versionId": binding["canonicalVersionId"],
             "roomTemplateId": place_id(tenant, "room", content["start"])}
    remaining = _places(content, tenant)
    templates = []
    for revision in binding["revisions"]:
        row = json.loads(revision["payload"])
        if revision["owner"] == "GAME_DESIGN_CONTROL_PLANE":
            if row["revisionKind"] == "TEMPLATE_CONFIG" and row["operation"] != "DECLARE_OWNER_SOURCE_INVENTORY":
                if row["operation"] != "CREATE":
                    return False
                templates.append(json.loads(row["configJson"])["content"])
            continue
        if revision["owner"] != "WORLD_MANAGEMENT":
            return False
        kind, field, expected = remaining.pop(row["aggregateId"])
        if (row["aggregateType"] != "WORLD_DESIGN_AGGREGATE_TYPE_" + kind
                or row["operation"] != "WORLD_DESIGN_MUTATION_OPERATION_UPSERT" or row[field] != expected):
            return False
        if kind == "REGION":
            graph = row["freshGraphDeclaration"]
            if (graph["tenantId"] != tenant or graph["versionId"] != binding["canonicalVersionId"]
                    or graph["startLocation"] != start):
                return False
        elif "freshGraphDeclaration" in row:
            return False
    return not remaining and templates == [_authored(content)]


def require_prepared(draft, raw):
    """Check both the authored template and the graph the owner will commit."""
    try:
        matches = _matches(json.loads(draft), json.loads(raw))
    except (KeyError, TypeError, ValueError, RecursionError):
        matches = False  # Neither a parser message nor a missing key may disclose private text.
    require(matches, "The prepared Draft is not the world in your content file")
