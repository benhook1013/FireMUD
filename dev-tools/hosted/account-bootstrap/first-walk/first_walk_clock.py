"""Qualification of the single Linux clock used by public first-walk LOGINs."""

import ctypes
import errno
import json
import os
import select
import subprocess
import sys
import time
from collections import deque
from contextlib import contextmanager, suppress
from pathlib import Path
from threading import Event, Lock, Thread

import first_walk_layout as layout
from kind_native_backing import require, uid, write_private

_BOOT = Path("/proc/sys/kernel/random/boot_id")
_ROLES = {*layout.SERVICES, *layout.BACKING}
_SECOND = 1_000_000_000
_SKEW_US = 5_000_000
_GUARD = 360 * _SECOND
_MARGIN = (360 - 300 - 2 * 5) * _SECOND  # LOGIN lifetime and the profile's skew allowance at both ends.
_HELD = "Public play is on clock hold. Stop the service and run clear-clock-hold with this folder"
_UNKNOWN = "Public play stays closed: cannot establish the latest LOGIN issuance time"
_LOST = "Public play stays closed. The latest LOGIN before restore could not be verified. This hold cannot be cleared"
_HOST = "Public play needs every service and store on this machine's one Kind node"
_FAULT = "Public play stopped because this machine's clock is no longer qualified"


def single_host(cluster):
    """The retained Kind identity alone does not prove that Docker shares this Linux kernel."""
    nodes = cluster.items("nodes")
    require(len(nodes) == 1, _HOST)
    node = nodes[0]
    metadata = node.get("metadata", {})
    boot = node.get("status", {}).get("nodeInfo", {}).get("bootID")
    require(metadata.get("name") == layout.NODE and metadata.get("uid") == cluster.scope.node_uid
            and not metadata.get("deletionTimestamp") and boot == uid(_BOOT.read_text().strip()), _HOST)
    present = set()
    for pod in cluster.items("pods"):
        name = pod["metadata"].get("labels", {}).get("app")
        if name in _ROLES:
            # The pinned Kind node runs ordinary containers. A different runtime might run a guest kernel.
            spec = pod.get("spec", {})
            require(spec.get("nodeName") == layout.NODE and not spec.get("runtimeClassName"), _HOST)
            if not pod["metadata"].get("deletionTimestamp"):
                present.add(name)
    require(present == _ROLES, _HOST)


class _NtpTime(ctypes.Structure):
    # glibc sys/timex.h, struct ntptimeval on 64-bit Linux.
    _fields_ = [("seconds", ctypes.c_long), ("fraction", ctypes.c_long), ("maxerror", ctypes.c_long),
                ("esterror", ctypes.c_long), ("tai", ctypes.c_long), ("reserved", ctypes.c_long * 4)]


@contextmanager
def linux_clock():
    """Read-only. A real-time timer remembers a step even if corrected between two reads."""
    require(sys.platform == "linux" and ctypes.sizeof(ctypes.c_long) == 8, "Public play needs 64-bit Linux")
    libc = ctypes.CDLL(None)
    require(all(hasattr(libc, name) for name in ("ntp_gettimex", "timerfd_create", "timerfd_settime")),
            "Cannot read Linux clock synchronization or watch for steps")
    fd = libc.timerfd_create(time.CLOCK_REALTIME, os.O_NONBLOCK | os.O_CLOEXEC)
    require(fd >= 0, "Cannot watch the Linux clock")
    try:
        # Python 3.11 and 3.12 have no os.timerfd_settime. Arm one distant absolute deadline.
        timer = (ctypes.c_long * 4)(0, 0, 1 << 33, 0)
        absolute, cancel_on_set = 1, 2
        require(libc.timerfd_settime(fd, absolute | cancel_on_set, ctypes.byref(timer), None) == 0,
                "Cannot watch for Linux clock steps")

        def check():
            now = _NtpTime()
            # TIME_OK and the four leap-second states are synchronized. TIME_ERROR is 5.
            require(0 <= libc.ntp_gettimex(ctypes.byref(now)) < 5 and now.seconds > 0
                    and 0 <= now.maxerror <= _SKEW_US and 0 <= now.esterror <= _SKEW_US,
                    "Linux clock is unsynchronized or outside the LOGIN skew allowance")
            if not select.select([fd], [], [], 0)[0]:
                return False
            # Reading ECANCELED acknowledges the step. It says nothing about its size.
            try:
                os.read(fd, 8)
            except OSError as failure:
                if failure.errno == errno.ECANCELED:
                    return True
                raise
            raise RuntimeError("Cannot watch the Linux clock")

        yield check, fd
    finally:
        os.close(fd)


def _save(folder, held, high):
    path = folder / "public-clock.json"
    pending = path.with_suffix(".pending")
    pending.unlink(missing_ok=True)
    write_private(pending, json.dumps({"held": held, "highestNs": high}))
    pending.replace(path)
    directory = os.open(folder, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


class PublicClock:
    """One local record outside world backup and restore, under the installation lock."""

    def __init__(self, cluster):
        self.cluster = cluster
        self.offsets = deque()
        self.covered = 0
        try:
            data = json.loads((cluster.folder / "public-clock.json").read_bytes())
        except FileNotFoundError:
            data = {"held": False, "highestNs": 0}
        require(data != {"held": True, "highestNs": None}, _LOST)
        require(isinstance(data, dict) and type(data.get("held")) is bool
                and type(data.get("highestNs")) is int and data["highestNs"] >= 0,
                "Public clock record is damaged. Access stays closed")
        self.held, self.high = data["held"], data["highestNs"]

    def save(self, held, *, reserve=0):
        self.covered = self.high + reserve
        _save(self.cluster.folder, held, self.covered)

    def include_issuance(self):
        # A jump ahead and back can happen entirely between reads. V147 retains each original
        # iat before the token can be used. Include pending candidates too, never infer from exp.
        try:
            issued = self.cluster.sql("account_service", """
SELECT CASE WHEN NOT pg_is_in_recovery() THEN coalesce(max(issued_at_epoch_second), 0) END
FROM account_gameplay_delegation_issuance_operations;""", timeout=5)
            require(isinstance(issued, str) and issued.isascii() and issued.isdecimal(), _UNKNOWN)
            self.high = max(self.high, int(issued) * _SECOND)
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as failure:
            raise RuntimeError(_UNKNOWN) from failure

    def _observe(self):
        before = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
        wall = time.time_ns()
        after = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
        require(wall > 0, "Cannot read the Linux clock")
        self.high = max(self.high, wall)
        # Compare progress, not just consecutive wall readings. Bracket the read so a slow
        # process is not itself a backward step. BOOTTIME counts time asleep too.
        # Small corrections can add up within a guard, but must not accumulate for months.
        while self.offsets and before - self.offsets[0][0] > _GUARD:
            self.offsets.popleft()
        self.offsets.append((after, wall - after))
        expected = before + max(offset for _, offset in self.offsets)
        require(wall + _MARGIN >= max(self.high, expected), "Linux clock moved back too far")
        return wall

    def sample(self, check):
        wall = self._observe()
        if check():
            self.include_issuance()
            require(wall + _MARGIN >= self.high, "Linux clock moved back behind a recorded LOGIN")
            self._observe()  # A correction might have happened after the first read.
        # Keep an upper bound on disk through an abrupt exit without syncing every half second.
        # A controlled stop, including a detected fault, replaces it with the actual high.
        if self.high > self.covered:
            self.save(True, reserve=30 * _SECOND)


def preserve_clock_hold(cluster, out):
    """Before the restore can be resumed, retain evidence that the incoming world may lack."""
    try:
        clock = PublicClock(cluster)
        if not clock.held:
            return
        clock.include_issuance()
    except (OSError, ValueError, RuntimeError):
        # The data restore may be needed precisely because the old primary is gone.
        _save(cluster.folder, True, None)
        out(_LOST)
    else:
        clock.save(True)


def clear_clock_hold(cluster):
    clock = PublicClock(cluster)
    require(clock.held, "There is no public clock hold to clear")
    single_host(cluster)
    clock.include_issuance()
    clock.save(True)  # Even a failed clear must retain a later issuer reading.
    with linux_clock() as (check, _):
        require(not check(), "Cannot confirm a stable clock. Public play stays closed")
        wall = time.time_ns()
        require(wall > 0 and not check(), "Cannot confirm a stable clock. Public play stays closed")
    remaining = clock.high + _GUARD - wall
    if remaining > 0:
        seconds = (remaining + _SECOND - 1) // _SECOND
        reason = "The clock was ahead. " if wall < clock.high else ""
        raise RuntimeError(f"{reason}Public play stays closed. At least {seconds} more seconds are needed "
                           "to cover the last possible LOGIN. There is no override")
    clock.high = wall
    clock.save(False)


class ClockWatch:
    """A stalled Kubernetes call or PLAY check must not leave forwards open after a clock fault."""

    def __init__(self, clock, check):
        self.clock, self._read = clock, check
        self._lock = Lock()
        self._children = []
        self._failed = False

    def _fail(self):
        self._failed = True
        for child in self._children:
            # Try every port. LocalPort.stop also reaps each child on the way out.
            with suppress(OSError):
                child.kill()
        self.clock.save(True)

    def _check(self):
        require(not self._failed, _FAULT)
        try:
            self.clock.sample(self._read)
        except Exception:
            self._fail()
            raise

    def check(self):
        with self._lock:
            self._check()

    def launch(self, *args, **options):
        # Serialize the last check and child publication with a failure in the watcher.
        with self._lock:
            self._children = [p for p in self._children if p.poll() is None]
            self._check()
            child = subprocess.Popen(*args, **options)
            self._children.append(child)
            return child

    def monitor(self, stop, fd):
        try:
            while not stop.is_set():
                select.select([fd], [], [], 0.5)
                self.check()
        except (OSError, RuntimeError, ValueError):
            # A failed select is itself loss of clock evidence.
            pass
        finally:
            with self._lock:
                if not stop.is_set() and not self._failed:
                    self._fail()


@contextmanager
def watch_clock(cluster):
    clock = PublicClock(cluster)
    require(not clock.held, _HELD)
    single_host(cluster)
    # Arm the hold before any forward. Even an interrupted write or a killed watcher
    # must leave the next service start closed until the operator can qualify it.
    clock.save(True)
    with linux_clock() as (check, fd):
        watch, done = ClockWatch(clock, check), Event()
        watch.check()
        monitor = Thread(target=watch.monitor, args=(done, fd), daemon=True)
        monitor.start()
        try:
            yield watch
        finally:
            done.set()
            monitor.join()
            watch.check()
            clock.save(False)
