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
_FILE_BYTES = 2 * 1024 * 1024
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
    require(len(raw) <= _FILE_BYTES, f"{path} is larger than 2 MiB")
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
    """MOVE stays in one region and LOOK distinguishes the two rooms by name."""
    content = json.loads(raw)
    rooms = content["rooms"]
    start = rooms[content["start"]]
    regions = {zone: key for key, region in content.get("regions", {}).items() for zone in region["zones"]}
    origin = regions.get(start["zone"], "region")
    for direction, target in sorted(start["exits"].items()):
        far = rooms[target]
        if (far["name"] != start["name"] and regions.get(far["zone"], "region") == origin
                and far["exits"].get(_BACK[direction]) == content["start"]):
            return Route(start["name"], direction.upper(), far["name"], _BACK[direction].upper())
    raise RuntimeError("The walking proof needs a return trip to a room with another name in the same region")


def topics(raw):
    """Each HELP topic's key and title."""
    return {key: topic["title"] for key, topic in json.loads(raw)["topics"].items()}


def source_digest(content):
    """Match WorldContent's canonical projection of the file (keys and directions are ASCII)."""
    selected = {key: content[key] for key in _PARTS}
    selected["rooms"] = {key: {field: room[field] for field in ("zone", "name", "description", "exits")}
                         for key, room in content["rooms"].items()}
    if content.get("things"):
        selected["things"] = {key: _thing(thing) for key, thing in content["things"].items()}
    if content.get("regions"):
        regions = {key: {"name": region["name"], "zones": sorted(region["zones"])}
                   for key, region in content["regions"].items()}
        if "region" in regions:
            remaining = set(content["zones"]).difference(*(region["zones"] for region in regions.values()))
            regions["region"]["zones"] = sorted([*regions["region"]["zones"], *remaining])
        selected["regions"] = regions
    return digest(json.dumps(selected, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))


def _thing(thing):
    """Like WorldThings: the plural falls back to the name, and what doesn't apply is left out."""
    # WorldContent canonicalizes numbers before checking the counts. Never round a fraction.
    def count(value):
        return int(value) if isinstance(value, float) and value.is_integer() else value

    kept = {field: thing[field] for field in ("stacks", "worn") if thing.get(field)}
    if thing.get("holds"):
        kept["holds"] = count(thing["holds"])
    if thing.get("starts"):
        kept["starts"] = {room: count(amount) for room, amount in thing["starts"].items()}
    return {"name": thing["name"], "plural": thing.get("plural", thing["name"]), "names": thing["names"],
            "carry": True, **kept}


def require_prepared(draft, raw):
    """Account compares the full part list. The operator checks the source fingerprint it covers."""
    require(json.loads(draft).get("world", {}).get("sourceDigest") == source_digest(json.loads(raw)),
            "The prepared Draft is not the world in your content file")
