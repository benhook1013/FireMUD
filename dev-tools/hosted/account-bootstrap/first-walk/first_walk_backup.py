"""Save the world to a folder on this machine, and put a saved world back into the same installation."""

import json
import os
from datetime import UTC, datetime
from hashlib import sha256

import first_walk_layout as layout
import first_walk_update as updates
from first_walk_release import applied_migrations, conflicts, image_migrations
from kind_native_backing import require, write_private

_SCHEMA = "firemud-playable-backup/v1"
_DATA, _FACTS = "data.tar.gz", "backup.json"


def backup(tool, target):
    """The services stop only while the data is copied inside the node. The file is written after that."""
    require(target.is_absolute() and target.resolve() == target, "Give the backup folder as an absolute path, not a link")
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(not target.stat().st_mode & 0o077 and not any(target.iterdir()), "The backup folder must be empty and private")
    require(tool.cluster.data_can_be_copied(), "The node has too little free disk space for a copy of the data")
    facts = {
        "schema": _SCHEMA, "at": datetime.now(UTC).isoformat(timespec="seconds"),
        "version": tool.journal.receipt("images")["head"], "cluster": tool.journal.receipt("cluster"),
        "migrations": {service: _written(applied_migrations(tool.cluster, database))
                       for service, database in layout.DATABASES.items()},
    }
    updates.write_before(tool)
    tool.journal.attempt(updates.STEP)  # If this is cut off, the next command puts the untouched copy back.
    tool.out("backup: stopping the game to copy its data")
    tool.stop_services()
    tool.cluster.stop(*layout.BACKING)
    tool.cluster.copy_data()
    tool.cluster.start(*layout.BACKING)
    tool.start_services()
    updates.forget_before(tool, {"backup": facts["at"]})
    tool.out("backup: the game runs again; writing the file")
    try:
        tool.cluster.save_copy(target / _DATA)
    finally:
        tool.cluster.forget_copy()
    # Written last: a folder without it is not a backup.
    write_private(target / _FACTS, json.dumps({**facts, "sha256": _digest(target / _DATA)}, indent=2) + "\n")
    tool.open_browser()
    tool.ensure_registered()
    tool.out(f"backup: finished in {target}")


def restore(tool, source):
    """Replaces the installed data. The version stays the installed one, which may be newer than the backup."""
    require((source / _FACTS).is_file(), "This folder holds no complete backup")
    facts = json.loads((source / _FACTS).read_bytes())
    require(facts.get("schema") == _SCHEMA, "This is another kind of backup")
    require(facts["cluster"] == tool.journal.receipt("cluster"),
            "This backup belongs to another installation. A world can only return to the cluster it was launched in")
    require(facts["sha256"] == _digest(source / _DATA), "The backup is damaged")
    images = tool.journal.receipt("images")
    if facts["version"] != images["head"]:
        require("local" in images, "This backup is from another version than the installed one")
        for service in layout.DATABASES:
            require(not conflicts(_read(facts["migrations"][service]),
                                  image_migrations(images["local"][service], tool.runner)),
                    f"The installed version can't run on this backup, because {service}'s migrations differ")
    require(tool.cluster.data_can_be_copied(), "The node has too little free disk space for the backup")
    tool.out(f"restore: putting back the world of {facts['at']}")
    tool.cluster.load_copy(source / _DATA)
    updates.write_before(tool)
    tool.journal.attempt(updates.STEP)  # If this is cut off, the next command finishes it.
    updates.put_back(tool)
    tool.reregister()
    tool.out("restore: finished")


def _written(migrations):
    return {".".join(map(str, version)): row for version, row in migrations.items()}


def _read(migrations):
    return {tuple(map(int, version.split("."))): row for version, row in migrations.items()}


def _digest(path):
    found = sha256()
    with open(path, "rb") as data:
        while part := data.read(1 << 20):
            found.update(part)
        os.fsync(data.fileno())
    return found.hexdigest()
