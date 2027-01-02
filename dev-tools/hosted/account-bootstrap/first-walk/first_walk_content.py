"""The world this installation publishes: one built content file, copied into the private folder.

The text may be private, so nothing here prints or records any of it. Account checks the content
itself and answers with the broken rule and the entry's key.
"""

import json
import os
import subprocess
import tempfile
import unicodedata
from collections import Counter, namedtuple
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


_PLAIN = {
    **dict.fromkeys("\u2018\u2019\u201a", "'"), **dict.fromkeys("\u201c\u201d\u201e", '"'),
    **dict.fromkeys("\u2010\u2011\u2012\u2013\u2014\u2015\u2212", "-"), "\u2022": "*",
    "\u0110": "D", "\u0111": "d", "\u0131": "i", "\u0141": "L", "\u0142": "l", "\u0152": "OE", "\u0153": "oe"}


def telnet_text(text):
    """How Telnet shows authored text: TCP Proxy's TelnetTextEncoder. The browser shows it unchanged."""
    def shown(character):
        if character < "\xff":
            return character
        if character in _PLAIN:
            return _PLAIN[character]
        letters = "".join(part for part in unicodedata.normalize("NFKD", character)
                          if unicodedata.category(part) not in ("Mn", "Mc", "Me", "Cf"))
        return letters if all(part < "\xff" for part in letters) else "?"

    return "".join(map(shown, unicodedata.normalize("NFC", text)))


def _file(path):
    try:
        return path.read_bytes()
    except OSError:
        raise RuntimeError(f"The world content file {path} can't be read") from None


def retain(folder, path, *, walk=True):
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
        if walk:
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
    """A way out of the starting room and straight back in one region, because MOVE stays in one.

    LOOK tells the two rooms apart by name, also as Telnet shows it. A name that no other room has comes first,
    so that another pair of rooms can't pass for these two.
    """
    content = json.loads(raw)
    rooms = content["rooms"]
    start = rooms[content["start"]]
    regions = {zone: key for key, region in content.get("regions", {}).items() for zone in region["zones"]}
    origin = regions.get(start["zone"], "region")
    used = Counter(telnet_text(str(room.get("name"))) for room in rooms.values())
    ways = [(direction, rooms[target]["name"]) for direction, target in sorted(start["exits"].items())
            if telnet_text(rooms[target]["name"]) != telnet_text(start["name"])
            and regions.get(rooms[target]["zone"], "region") == origin
            and rooms[target]["exits"].get(_BACK[direction]) == content["start"]]
    for direction, far in sorted(ways, key=lambda way: used[telnet_text(way[1])] > 1):
        return Route(start["name"], direction.upper(), far, _BACK[direction].upper())
    raise RuntimeError("The walking proof needs a return trip to a room with another name, also as Telnet shows it, in the same region")


def topics(raw):
    """Each HELP topic's key and title."""
    return {key: topic["title"] for key, topic in json.loads(raw)["topics"].items()}


def source_digest(content):
    """Match WorldContent's canonical projection of the file (keys and directions are ASCII)."""
    selected = {key: content[key] for key in _PARTS}
    selected["rooms"] = {key: {field: room[field] for field in ("zone", "name", "description", "exits")}
                         for key, room in content["rooms"].items()}
    for key in ("people", "defaults"):
        if content.get(key):
            selected[key] = _whole_counts(content[key])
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


def _whole_counts(value):
    """Match canonical whole quantities in starts, containers and gifts. Never round fractions."""
    if isinstance(value, dict):
        return {key: _whole_counts(item) for key, item in value.items()}
    if isinstance(value, list):
        return [_whole_counts(item) for item in value]
    return int(value) if isinstance(value, float) and value.is_integer() else value


def _thing(thing):
    """Like WorldThings: the plural falls back to the name, and what doesn't apply is left out."""
    thing = _whole_counts(thing)
    if "room" in thing:
        return thing
    kept = {field: thing[field] for field in ("stacks", "worn", "examine") if thing.get(field)}
    if thing.get("holds"):
        kept["holds"] = thing["holds"]
    if thing.get("starts"):
        kept["starts"] = thing["starts"]
    return {"name": thing["name"], "plural": thing.get("plural", thing["name"]), "names": thing["names"],
            "carry": True, **kept}


def require_prepared(draft, raw):
    """Account compares the full part list. The operator checks the source fingerprint it covers."""
    require(json.loads(draft).get("world", {}).get("sourceDigest") == source_digest(json.loads(raw)),
            "The prepared Draft is not the world in your content file")
