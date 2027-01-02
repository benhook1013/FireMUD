"""The install lock, the retained journal and the owner-only folder of one first-walk installation."""

import fcntl
import json
import os
import stat
from contextlib import ExitStack, contextmanager
from pathlib import Path
from uuid import UUID, uuid4

import first_walk_layout  # noqa: F401 - makes the shared Kind modules importable
from kind_native_backing import require, write_private

_JOURNAL_SCHEMA = "firemud-playable-dev-install-journal/v1"


class OutcomeUnknown(RuntimeError):
    """A sent change has no provable result. Never repeat it blindly."""


def private_folder(path):
    """Create or check one owner-only folder. It holds keys, so it must be outside every checkout."""
    path = Path(path)
    require(path.is_absolute(), "The install folder must be an absolute path")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(path.resolve() == path, "The install folder must not go through a link")
    meta = path.lstat()
    require(
        stat.S_ISDIR(meta.st_mode) and meta.st_uid == os.geteuid() and not stat.S_IMODE(meta.st_mode) & 0o077,
        "The install folder must belong to you with mode 0700",
    )
    require(
        not any((parent / ".git").exists() for parent in (path, *path.parents)),
        "The install folder must be outside every Git checkout",
    )
    return path


@contextmanager
def install_lock(folder, *, publishing=False):
    """Play can release the publication lock after startup while retaining the installation lock."""
    with ExitStack() as installation, ExitStack() as publication:
        if not publishing:
            installation.enter_context(_exclusive(folder / "install.lock"))
        publication.enter_context(_exclusive(folder / "publish.lock"))
        yield publication.close


@contextmanager
def _exclusive(path):
    descriptor = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600)
    try:
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError("Another first-walk install is running; it is the only allowed changer") from None
        yield
    finally:
        os.close(descriptor)


def successor_publication_pending(folder):
    """Read only the retained successor marker; do not create or repair a journal."""
    path = folder / "successor"
    try:
        directory = path.lstat()
    except FileNotFoundError:
        return False
    except OSError as error:
        raise RuntimeError("The successor publication journal needs manual inspection; maintenance stopped") from error
    try:
        require(stat.S_ISDIR(directory.st_mode), "Successor publication journal is unavailable")
        journal = path / "journal.json"
        try:
            meta = journal.lstat()
        except FileNotFoundError:
            return False
        require(stat.S_ISREG(meta.st_mode), "Successor publication journal is unavailable")
        body = json.loads(journal.read_bytes())
        require(isinstance(body, dict) and body.get("schema") == _JOURNAL_SCHEMA,
                "Unknown successor publication journal format")
        operations, steps = body.get("operations"), body.get("steps")
        require(isinstance(operations, dict) and isinstance(steps, dict)
                and isinstance(body.get("signIns"), dict) and "registration" in body,
                "Invalid successor publication journal")
        for name, value in operations.items():
            require(isinstance(name, str) and isinstance(value, str)
                    and str(UUID(value)) == value and UUID(value).int != 0,
                    "Invalid successor operation ID")
        for name, step in steps.items():
            require(isinstance(name, str) and isinstance(step, dict)
                    and step.get("state") in ("ATTEMPTED", "DONE")
                    and (step["state"] != "DONE" or "receipt" in step),
                    "Invalid successor publication step")
        started = "draft-operator" in operations or "draft-target" in operations
        published = steps.get("publish", {}).get("state") == "DONE"
        require(not published or (
                    "draft-operator" in operations and "draft-target" in operations
                    and all(steps.get(name, {}).get("state") == "DONE"
                            for name in ("content", "draft", "deliver", "review", "commit"))),
                "Invalid successor publication completion")
        return started and not published
    except (OSError, ValueError, TypeError, RuntimeError) as error:
        raise RuntimeError("The successor publication journal needs manual inspection; maintenance stopped") from error


def require_maintenance_publication_idle(folder, command, journal):
    """Hold new maintenance while the independently journaled successor is unfinished."""
    if command not in ("update", "restart-services", "backup", "restore", "public"):
        return
    if not successor_publication_pending(folder):
        return
    # These two commands already recover their own retained attempts without
    # beginning new work. Backup and restore start a new copy; interrupted
    # copies can be recovered through the existing reregister/play paths.
    resuming = ((command == "update" and journal.state("update") == "ATTEMPTED")
                or (command == "restart-services" and journal.state("restart") == "ATTEMPTED"))
    require(resuming, "Finish publish-world before starting new maintenance")


class Journal:
    """What was started, what finished and which operation IDs belong to it. Never holds a secret."""

    def __init__(self, folder):
        self._path = folder / "journal.json"
        if self._path.exists():
            self._body = json.loads(self._path.read_bytes())
            require(self._body.get("schema") == _JOURNAL_SCHEMA, "This folder holds another journal format")
        else:
            self._body = {"schema": _JOURNAL_SCHEMA, "operations": {}, "steps": {}, "registration": None,
                          "signIns": {}}  # The first change writes it. ``status`` reads without the lock.

    def _write(self, body=None):
        if body is None:
            body = self._body
        pending = self._path.with_suffix(".pending")
        pending.unlink(missing_ok=True)
        write_private(pending, json.dumps(body, indent=2, sort_keys=True) + "\n")
        descriptor = os.open(pending, os.O_RDONLY)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)
        os.replace(pending, self._path)
        directory = os.open(self._path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
        self._body = body

    def operation(self, name):
        """One retained UUID per operation, written down before anything can use it."""
        if name not in self._body["operations"]:
            self._body["operations"][name] = str(uuid4())
            self._write()
        value = self._body["operations"][name]
        require(str(UUID(value)) == value and UUID(value).int != 0, "The retained operation ID is damaged")
        return value

    def set_operation(self, name, value):
        """Remember which operation another record refers to."""
        self._body["operations"][name] = value
        self._write()

    def replace_operation(self, name):
        """Only for an operation whose owner proved that it lapsed unused."""
        self._body["operations"].pop(name, None)
        self._write()
        return self.operation(name)

    def replace_operations(self, *names):
        """Renew one request's related IDs together after its owner proves it lapsed unused."""
        operations = self._body["operations"].copy()
        for name in names:
            operations[name] = str(uuid4())
        self._write({**self._body, "operations": operations})

    def current_sign_in(self, name, now, seconds):
        """Return the sign-in that can still be repeated, without starting another one."""
        held = self._body["signIns"].get(name)
        if held is None:
            return None
        elapsed = now - held["at"]
        require(elapsed >= 0, "The clock moved backward. Check the clock before retrying publication.")
        if elapsed >= seconds:
            return None
        return held["request"], held["context"]

    def sign_in(self, name, now, seconds):
        """Reuse a current sign-in or record a new one before sending it."""
        current = self.current_sign_in(name, now, seconds)
        if current is not None:
            return current
        held = self._body["signIns"][name] = {"request": str(uuid4()), "context": str(uuid4()), "at": now}
        self._write()
        return held["request"], held["context"]

    def state(self, step):
        return self._body["steps"].get(step, {}).get("state")

    def restore_slot(self):
        if self.state("restore") != "ATTEMPTED":
            return None
        slot = self._body["steps"]["restore"].get("slot")
        require(type(slot) is int and slot in (0, 1), "The restore record is damaged")
        return slot

    def attempt_restore(self, slot):
        """Switch to the new, complete copy in one journal write. It also takes the place of a cut-off backup."""
        self._body["steps"]["restore"] = {"state": "ATTEMPTED", "slot": slot}
        if self.backup_attempted():
            self._body["steps"]["update"] = {"state": "DONE", "receipt": {"replaced": True}}
        self._write()

    def receipt(self, step):
        require(self.state(step) == "DONE", f"Step {step} has not finished")
        return self._body["steps"][step]["receipt"]

    def attempt(self, step):
        self._body["steps"][step] = {"state": "ATTEMPTED"}
        if step == "update":
            self._body["steps"][step]["copyRequired"] = False
        self._write()

    def attempt_backup(self):
        """Recovered like an update, but no version or data changed, so an explicit discard may replace it."""
        self._body["steps"]["update"] = {"state": "ATTEMPTED", "copyRequired": False, "backup": True}
        self._write()

    def backup_attempted(self):
        return self.state("update") == "ATTEMPTED" and self._body["steps"]["update"].get("backup") is True

    def mark_update_copy(self):
        """No manifest may change until rollback knows it must find this copy."""
        require(self.state("update") == "ATTEMPTED", "No update is in progress")
        self._body["steps"]["update"]["copyRequired"] = True
        self._write()

    def update_copy_required(self):
        return self._body["steps"]["update"].get("copyRequired") is not False

    def finish(self, step, receipt):
        self.finish_together({step: receipt})
        return receipt

    def finish_together(self, receipts):
        """Several steps in one write, for a change that must be seen as a whole or not at all."""
        # The exit code relies on ATTEMPTED until the directory sync confirms the rename.
        steps = self._body["steps"].copy()
        for step, receipt in receipts.items():
            steps[step] = {"state": "DONE", "receipt": receipt}
        self._write({**self._body, "steps": steps})

    @property
    def registration(self):
        """The newest registration this tool sent, as {digest, revision, state}."""
        return self._body["registration"]

    @registration.setter
    def registration(self, value):
        self._body["registration"] = value
        self._write()
