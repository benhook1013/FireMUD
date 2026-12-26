"""The world this installation publishes: one built content file, copied into the private folder.

The text may be private, so nothing here prints or records any of it. Account checks the content
itself and answers with the broken rule and the entry's key.
"""

import json
import subprocess
from collections import namedtuple
from pathlib import Path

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
    copy.unlink(missing_ok=True)
    write_private(copy, raw)
    return {"sha256": digest(raw), "commit": _commit(path), "file": str(path)}


def _commit(path):
    """The commit that holds exactly these bytes, or None."""
    def git(*command):
        return subprocess.run(["git", "-C", str(path.parent), *command], capture_output=True, check=False)

    head = git("rev-parse", "HEAD")
    if head.returncode or git("ls-files", "--error-unmatch", "--", path.name).returncode:
        return None
    if git("status", "--porcelain", "--", path.name).stdout.strip():
        return None
    return head.stdout.decode("ascii").strip()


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


def require_prepared(draft, raw):
    """The owner's exact Draft must hold the rooms, ways, start and topics of this file, nothing else."""
    content = json.loads(raw)
    rows = list(_revisions(json.loads(draft)))
    names = {part: {row["aggregateId"]: row[part]["name"] for row in rows if part in row} for part in ("zone", "room")}
    wanted_rooms = content["rooms"].values()
    found = {
        "zones": sorted(names["zone"].values()),
        "rooms": sorted((names["zone"][row["room"]["zoneId"]], row["room"]["name"], row["room"]["description"])
                        for row in rows if "room" in row),
        "exits": sorted((names["room"][row["roomExit"]["fromRoomId"]], row["roomExit"]["direction"],
                         names["room"][row["roomExit"]["toRoomId"]]) for row in rows if "roomExit" in row),
        "start": [names["room"][row["freshGraphDeclaration"]["startLocation"]["roomTemplateId"]]
                  for row in rows if "freshGraphDeclaration" in row],
        "topics": [value["topics"] for value in _authored(json.loads(draft))],
        "other": [row for row in rows if not {"region", "zone", "room", "roomExit"} & row.keys()],
    }
    require(found == {
        "zones": sorted(content["zones"].values()),
        "rooms": sorted((content["zones"][room["zone"]], room["name"], room["description"]) for room in wanted_rooms),
        "exits": sorted((room["name"], direction.upper(), content["rooms"][target]["name"])
                        for room in wanted_rooms for direction, target in room["exits"].items()),
        "start": [content["rooms"][content["start"]]["name"]],
        "topics": [content["topics"]],
        "other": [],
    }, "The prepared Draft is not the world in your content file")


def _nested(node):
    """Every object in the Draft. Payloads are JSON text inside JSON."""
    if isinstance(node, dict):
        yield node
        children = node.values()
    elif isinstance(node, list):
        children = node
    elif isinstance(node, str) and node.startswith("{"):
        try:
            children = [json.loads(node)]
        except ValueError:
            return  # Text of the game that only looks like an object.
    else:
        return
    for child in children:
        yield from _nested(child)


def _revisions(draft):
    return (node for node in _nested(draft) if "aggregateType" in node and "logicalRevisionId" in node)


def _authored(draft):
    return (node["content"] for node in _nested(draft) if "supportedSettings" in node and "content" in node)
