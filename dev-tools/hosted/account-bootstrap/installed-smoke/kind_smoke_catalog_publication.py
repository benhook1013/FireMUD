"""The native Game Session catalog writer's exact link/unlink publication boundary."""

import stat
import time
from dataclasses import dataclass, replace

MAX_CATALOG_BYTES = 32 * 1024 * 1024
METADATA_FORMAT = "%d|%i|%u|%a|%h|%s|%y|%z|%f"

# Sample the writer's native final name and, in the one legal linked phase,
# its own matching temporary name. A link can finish while we sample it.
PROBE = r"""
set -eu
target=$1
format=$2
observe() { stat -c "$format" -- "$1"; }
exists() { [ -e "$1" ] || [ -L "$1" ]; }
if ! exists "$target"; then
    printf '%s\n' MISSING
    exit 0
fi
before=$(observe "$target")
printf '%s\n' "$before"
IFS='|' read -r dev inode uid mode links rest <<EOF
$before
EOF
if [ "$links" = 2 ]; then
    for partial in "${target%/*}"/catalogs-*.partial; do
        if exists "$partial"; then
            candidate=$(observe "$partial") || continue
            if [ "$candidate" = "$before" ]; then
                printf '%s\n' "$candidate"
            fi
        fi
    done
    observe "$target"
fi
"""


@dataclass(frozen=True)
class Publication:
    device: int
    inode: int
    owner: int
    mode: int
    links: int
    size: int
    modified: str
    changed: str
    kind: int

    @classmethod
    def parse(cls, line: str) -> "Publication":
        device, inode, owner, mode, links, size, modified, changed, kind = line.split("|")
        return cls(
            int(device), int(inode), int(owner), int(mode, 8), int(links), int(size), modified, changed, int(kind, 16),
        )

    def require_bound_file(self, *, writer_uid: int, device: int) -> None:
        if (
            self.device != device
            or self.inode <= 0
            or self.owner != writer_uid
            or self.mode != 0o600
            or not stat.S_ISREG(self.kind)
            or not 0 < self.size <= MAX_CATALOG_BYTES
            or not self.modified
            or not self.changed
        ):
            raise ValueError("Catalog publication is not the exact bounded private writer file")


def _completes(pending: Publication, ready: Publication) -> bool:
    # Removing the writer's own temporary link can change ctime, not bytes,
    # mtime, mode, owner or file identity.
    return ready.links == 1 and replace(ready, links=2, changed=pending.changed) == pending


def parse_probe(raw: bytes, *, writer_uid: int, device: int) -> Publication | None:
    """Distinguish only absence, the exact writer link pair, and single-link readiness."""
    lines = raw.decode("ascii").splitlines()
    if lines == ["MISSING"]:
        return None
    if not 1 <= len(lines) <= 3:
        raise ValueError("Unexpected native catalog publication observation")
    before = Publication.parse(lines[0])
    before.require_bound_file(writer_uid=writer_uid, device=device)
    if before.links == 1 and len(lines) == 1:
        return before
    if before.links != 2 or len(lines) not in (2, 3):
        raise ValueError("Unexpected native catalog publication link count")
    after = Publication.parse(lines[-1])
    if _completes(before, after) and (len(lines) == 2 or lines[1] == lines[0]):
        # The exact file completed while we sampled the native link pair.
        return after
    if len(lines) == 3 and lines[1] == lines[0] and after == before:
        return before
    raise ValueError("Catalog publication changed or is missing its exact temporary writer link")


def wait_for_publication(observe, *, seconds: float, clock=time.monotonic, pause=time.sleep) -> Publication:
    """Bound only the initial permitted writer phases; never retry a refusal."""
    if not 0 < seconds <= 100:
        raise ValueError("Invalid initial catalog publication budget")
    deadline = clock() + seconds
    pending = None
    while (remaining := deadline - clock()) > 0:
        state = observe(deadline)
        if clock() >= deadline:
            break
        if pending is not None and (
            state is None or (state != pending and not _completes(pending, state))
        ):
            raise ValueError("Catalog publication identity changed before completion")
        if state is not None:
            if state.links == 1:
                return state
            if state.links != 2:
                raise ValueError("Unexpected pending catalog publication state")
            pending = state
        pause(min(0.25, max(0, deadline - clock())))
    raise TimeoutError("Timed out waiting for the exact Game Session catalog publication")
