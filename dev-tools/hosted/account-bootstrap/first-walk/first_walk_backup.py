"""Save the world to a folder on this machine, and put a saved world back into the same installation."""

import io
import json
import os
import subprocess
import tarfile
from datetime import UTC, datetime
from hashlib import sha256
from pathlib import PurePosixPath

import first_walk_layout as layout
import first_walk_update as updates
from first_walk_clock import keep_issuance, preserve_clock_hold
from first_walk_keys import lifecycle_objects
from first_walk_release import applied_migrations, image_migrations
from kind_native_backing import require, write_private

_SCHEMA = "firemud-playable-backup/v1"
_DATA, _FACTS = "data.tar.gz", "backup.json"
# The rest of an installation: its keys, passwords, terms and record, and the two objects that only the cluster has,
# Account's signing key and its public half. ``restore`` needs none of it, because it stays
# where that is still there. Without it the data of a lost machine could never be used again.
_INSTALLATION, _FILES = "installation.tar.gz", ("keys", "terms", "journal.json", "public.json", "telnet-edge", "world-content.json", "successor")
# Kubernetes' store and keys. Many records name this cluster's IDs, and no other cluster can be given them by hand.
_IDENTITY = "cluster.tar.gz"
_DIGESTS = {_DATA: "sha256", _INSTALLATION: "installationSha256", _IDENTITY: "clusterSha256"}


def backup(tool, target, *, before_restore=False):
    """The services stop only while the data is copied inside the node. The file is written after that.

    A world that has lost data is saved only before a restore. As an ordinary backup it would take a good one's place.
    """
    if not before_restore:
        tool.require_whole_coordination()
    require(target.is_absolute() and target.resolve() == target, "Give the backup folder as an absolute path, not a link")
    # The names of new folders are kept in the folders above them, up to the first that was there before.
    above = list(target.parents)
    named = above[:next(place for place, folder in enumerate(above) if folder.is_dir()) + 1]
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(not target.stat().st_mode & 0o077 and not any(target.iterdir()), "The backup folder must be empty and private")
    tool.cluster.forget_copy()  # An older copy must never be taken for the one this makes.
    require(tool.cluster.data_can_be_copied(), "The node has too little free disk space for a copy of the data")
    facts = {
        "schema": _SCHEMA, "at": datetime.now(UTC).isoformat(timespec="seconds"),
        "version": tool.journal.receipt("images")["head"], "cluster": tool.journal.receipt("cluster"),
        "migrations": {service: _written(applied_migrations(tool.cluster, database))
                       for service, database in layout.DATABASES.items()},
        "bytes": tool.cluster.data_bytes(),
    }
    _save_installation(tool, target / _INSTALLATION)
    tool.cluster.save_identity(target / _IDENTITY)
    keep_issuance(tool.cluster)  # A restore may take the place of a backup that was cut off and left Account's store stopped.
    updates.write_before(tool)
    tool.journal.attempt_backup()  # If this is cut off, the next command puts the untouched copy back.
    tool.out("backup: stopping the game to copy its data")
    tool.stop_services()
    tool.cluster.stop(*layout.BACKING)
    tool.cluster.copy_data()
    tool.cluster.start(*layout.BACKING)
    tool.start_services()
    updates.forget_before(tool, {"backup": facts["at"]})
    tool.out("backup: the game runs again; writing the file")
    try:
        require(tool.cluster.copy_is_whole(), "The copy misses a part of the data, so there is no backup")
        tool.cluster.save_copy(target / _DATA)
    finally:
        try:
            tool.cluster.forget_copy()
        except (RuntimeError, OSError, subprocess.SubprocessError):
            # The file is what counts, and the next backup or update removes the copy first.
            tool.out("backup: the copy inside the node could not be removed and still takes up space")
    # Written last: a folder without it is not a backup.
    write_private(target / _FACTS, json.dumps({
        **facts, **{key: _digest(target / name) for name, key in _DIGESTS.items()}}, indent=2) + "\n")
    for folder in (target, *named):
        _keep_names(folder)
    if not before_restore:
        tool.open_browser()
        tool.ensure_registered()
    tool.out(f"backup: finished in {target}")


def restore(tool, source, *, keep=None):
    """Replaces the installed data. The version stays the installed one, which may be newer than the backup.

    ``keep`` is where the world of this moment is saved first. Nothing else keeps it.
    """
    require((source / _FACTS).is_file(), "This folder holds no complete backup")
    facts = json.loads((source / _FACTS).read_bytes())
    require(facts.get("schema") == _SCHEMA, "This is another kind of backup")
    require(facts["cluster"] == tool.journal.receipt("cluster"),
            "This backup belongs to another installation. A world can only return to the cluster it was launched in")
    for name, known in _DIGESTS.items():
        require((source / name).is_file() and facts.get(known) == _digest(source / name), f"The backup's {name} is damaged")
    images = tool.journal.receipt("images")
    if facts["version"] != images["head"]:
        require("local" in images, "This backup is from another version than the installed one")
        for service in layout.DATABASES:
            applied = _read(facts["migrations"][service])
            packaged = image_migrations(images["local"][service], tool.runner)
            reasons = updates.world_conflicts(service, applied, packaged)
            if reasons:
                raise RuntimeError(f"The installed version can't run on this backup, because {service}'s migrations differ. "
                                   + ", ".join(reasons))
    require(_only_data(source / _DATA), "The backup's data holds something that a backup never has")
    slot = 1 if tool.journal.restore_slot() == 0 else 0
    if not tool.cluster.data_can_be_copied(facts["bytes"]):
        # An interrupted staging attempt may have filled the inactive slot without recording it.
        # Reclaim only that slot under the existing node writer lock, keeping any journaled copy.
        tool.cluster.forget_restore(slot)
        require(tool.cluster.data_can_be_copied(facts["bytes"]), "The node has too little free disk space for the backup")
    if keep is not None:
        tool.out("restore: saving the present world first")
        backup(tool, keep, before_restore=True)
    tool.out(f"restore: putting back the world of {facts['at']}")
    tool.out("restore: old passwords, accounts blocked since then and sign-ins ended since then come back with it")
    tool.cluster.load_copy(source / _DATA, slot)
    if not tool.cluster.copy_is_whole(slot):
        tool.cluster.forget_restore(slot)
        raise RuntimeError("The backup misses a part of the data. Nothing was changed")
    if tool.journal.restore_slot() is None and not tool.journal.backup_attempted():
        # What this one replaces kept the time already, and may have left Account's store stopped.
        preserve_clock_hold(tool.cluster, tool.out)
    tool.journal.attempt_restore(slot)
    finish_restore(tool)
    tool.reregister()
    tool.out(f"restore: finished. Before players come back, repeat every block and password change made since {facts['at']}")


def finish_restore(tool):
    """Repeat from the same complete copy until the installed services have started on it."""
    slot = tool.journal.restore_slot()
    require(slot is not None and tool.cluster.copy_is_whole(slot),
            "The staged restore is incomplete. Supply a complete backup with restore --from DIR --discard-current")
    with tool.registration.everything_stops():
        tool.cluster.stop(layout.WORLD)
        tool.stop_services()
        tool.cluster.stop(*layout.BACKING)
        tool.cluster.copy_back(slot)
        tool.journal.registration = None
        tool.cluster.start(*layout.BACKING)
        updates.mark_restored(tool.cluster)
        tool.start_services()
    tool.journal.finish("restore", {})
    try:
        tool.cluster.forget_copy()  # A backup that this replaced may have left one.
        for previous in (0, 1):
            tool.cluster.forget_restore(previous)
    except (RuntimeError, OSError, subprocess.SubprocessError):
        tool.out("restore: a staged copy remains in the node. The next restore removes it")


def _only_data(path):
    """Whether it holds only plain files and folders of the four stores. It is unpacked as root in the node."""
    with tarfile.open(path, "r|gz") as archive:
        for entry in archive:
            parts = PurePosixPath(entry.name).parts
            if entry.name.startswith("/") or ".." in parts or not (entry.isreg() or entry.isdir()):
                return False
            if parts and (parts[0] not in layout.BACKING or len(parts) == 1 and not entry.isdir()):
                return False
    return True


def _save_installation(tool, path):
    signer = json.dumps([tool.cluster.get(row["kind"].lower(), row["metadata"]["name"])
                         for row in lifecycle_objects()]).encode()
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as target:
        with tarfile.open(fileobj=target, mode="w:gz") as archive:
            for name in _FILES:
                if (tool.folder / name).exists():
                    archive.add(tool.folder / name, name)
            entry = tarfile.TarInfo("signer.json")
            entry.size, entry.mode = len(signer), 0o600
            archive.addfile(entry, io.BytesIO(signer))
        target.flush()
        os.fsync(target.fileno())


def _written(migrations):
    return {".".join(map(str, version)): row for version, row in migrations.items()}


def _read(migrations):
    return {tuple(map(int, version.split("."))): row for version, row in migrations.items()}


def _keep_names(folder):
    """After this a power cut can't lose the files' names any more."""
    directory = os.open(folder, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def _digest(path):
    found = sha256()
    with open(path, "rb") as data:
        while part := data.read(1 << 20):
            found.update(part)
        os.fsync(data.fileno())
    return found.hexdigest()
