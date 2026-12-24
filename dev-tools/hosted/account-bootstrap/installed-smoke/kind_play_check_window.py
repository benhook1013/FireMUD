"""Bracket one fixture PLAY with complete owner checks when its issuer scope opens and closes.

The Account admission lease lives for 15 seconds, and one complete owner check takes seconds. Inside
the open window, owners answer from evidence that was already checked in full. Every owner that did so
is checked in full again before the window closes. This is not continuous proof: a setting changed and
restored inside the window is excluded only by the installation's mutation fence.
"""

import json
import os
from contextlib import suppress
from threading import Lock
from time import time_ns

from kind_native_backing import require
from kind_serial_hold import parallel_current_reads

RECEIPT = "installed-play-check-window-receipt.json"
_SCHEMA = "firemud.installed-play-check-window/v1"
_COVERAGE = (
    "Complete owner checks ran when each window opened and closed, not continuously. "
    "Answers inside a window used evidence sealed by an earlier complete check."
)
_PLAY_OWNERS = {"issuer", "region", "initial-account"}


def _now():
    return time_ns() // 1_000_000


class PlayCheckWindow:
    def __init__(self, root):
        self._path = root / RECEIPT
        self._lock = Lock()
        self._state = "idle"
        self._closing_checks = {}
        self._windows = []

    def open(self):
        """Start a window only after its issuer owner passed a complete check."""
        with self._lock:
            require(self._state == "idle", "A prior PLAY check window did not close successfully")
            self._state = "open"
            self._closing_checks = {}
            self._windows.append({"openedAtEpochMillis": _now(), "outcome": "OPEN"})

    def open_generation(self):
        """Identify this exact open window, not a prior successful PLAY."""
        with self._lock:
            return len(self._windows) if self._state == "open" else None

    def require_open(self, *, generation=None):
        with self._lock:
            require(
                self._state == "open" and (generation is None or generation == len(self._windows)),
                "The PLAY check window is not open or has changed",
            )

    def join(self, owner, closing_check, *, generation=None):
        """Owe one complete closing check, or return false when only a complete check may answer."""
        with self._lock:
            if self._state != "open" or (generation is not None and generation != len(self._windows)):
                return False
            self._closing_checks[owner] = closing_check
            return True

    def close(self, issuer_check):
        """Run every owed check. Any refusal leaves this window failed for the rest of the run."""
        with self._lock:
            require(self._state == "open", "The PLAY check window is not open")
            self._state = "closing"
            checks = {**self._closing_checks, "issuer": issuer_check}
        started = _now()
        try:
            parallel_current_reads(**checks)
        except BaseException:
            self._finish("failed", "CLOSING_CHECK_FAILED", checks, started)
            raise
        self._finish("idle", "PASSED", checks, started)

    def abandon(self):
        """Record a scope that ended without its closing checks."""
        with self._lock:
            pending = self._state in {"open", "closing"}
        if pending:
            self._finish("failed", "NOT_CLOSED", {}, _now())

    def _finish(self, state, outcome, checks, started):
        with self._lock:
            # A receipt that cannot be written must not leave a usable window behind.
            self._state = "failed"
            self._windows[-1].update({
                "outcome": outcome, "closingOwners": sorted(checks),
                "closingStartedAtEpochMillis": started, "closedAtEpochMillis": _now(),
            })
            pending = self._path.with_suffix(".pending")
            with suppress(FileNotFoundError):
                pending.unlink()
            with os.fdopen(os.open(pending, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as receipt:
                json.dump({
                    "schema": _SCHEMA, "checkedAt": ["OPEN", "CLOSE"], "continuous": False,
                    "coverage": _COVERAGE, "windows": self._windows,
                }, receipt, sort_keys=True)
            pending.replace(self._path)
            self._state = state


def read_passed_play_window(root):
    """Return the run's bracket receipt only when a complete PLAY passed every closing check."""
    receipt = json.loads((root / RECEIPT).read_bytes())
    windows = receipt["windows"]
    require(
        receipt["schema"] == _SCHEMA and receipt["continuous"] is False
        and all(window["outcome"] == "PASSED" for window in windows)
        and any(set(window["closingOwners"]) == _PLAY_OWNERS for window in windows),
        "Installed PLAY lacks its complete closing owner checks",
    )
    return receipt
