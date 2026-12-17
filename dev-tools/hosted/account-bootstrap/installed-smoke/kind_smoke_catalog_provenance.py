"""Retain only bounded provenance from observations the installed owners already made."""

import hashlib
import json
import os
import re
from tempfile import NamedTemporaryFile
from uuid import UUID

RECEIPT_NAME = "catalog-provenance-receipt.json"

# Keep the existing pre-release absence guard; only a demonstrably accessible directory
# with neither a target nor a symlink at the leaf earns an evidence checkpoint.
PRIOR_ABSENCE_PROBE = r"""
directory=$1
target=$directory/catalogs.json
test ! -e "$target" || exit 1
if test ! -L "$directory" && test -d "$directory" && test -r "$directory" && test -x "$directory" \
    && test ! -L "$target"; then
    printf '%s\n' absent-directory-entry
fi
"""



def _exact(text, pattern):
    if not isinstance(text, str) or not re.fullmatch(pattern, text):
        raise ValueError("Invalid catalog provenance identity")
    return text


def _uuid(value):
    value = UUID(str(value))
    if not value.int:
        raise ValueError("Invalid catalog provenance UUID")
    return str(value)


def _positive_decimal(value):
    return _exact(str(value), r"[1-9][0-9]{0,19}")


def _device(value):
    return _exact(str(value), r"0|[1-9][0-9]{0,19}")


def write_catalog_provenance(root, env, head, operation, terminal, mount, ready, captured):
    # There is no hosted-attempt attribution for a standalone local invocation.
    if env.get("GITHUB_ACTIONS") != "true":
        return
    writer = captured.writer
    container_id = _exact(writer.container_id, r"containerd://[a-f0-9]{64}")
    container_digest = "sha256:" + hashlib.sha256(container_id.encode("ascii")).hexdigest()
    if (
        terminal["outcome"] != "committed"
        or _uuid(terminal["operation"]) != _uuid(operation)
        or mount["priorAbsenceObserved"] is not True
        or mount["fixture"] != terminal["fixture"]
        or mount["runId"] != env["GITHUB_RUN_ID"]
        or mount["runAttempt"] != env["GITHUB_RUN_ATTEMPT"]
        or mount["podUid"] != writer.uid
        or mount["containerIdentityDigest"] != container_digest
        or ready.links != 1
        or captured.file_identity != (ready.device, ready.inode)
        or _device(mount["device"]) != _device(ready.device)
    ):
        raise ValueError("Catalog provenance observations do not belong to the same installed writer")
    receipt = {
        "schema": "firemud.installed-runtime-catalog-provenance.v1",
        "runId": _positive_decimal(env["GITHUB_RUN_ID"]),
        "runAttempt": _positive_decimal(env["GITHUB_RUN_ATTEMPT"]),
        "checkoutSha": _exact(head, r"[a-f0-9]{40}"),
        "fixture": _exact(terminal["fixture"], r"[a-z0-9][a-z0-9-]{0,62}"),
        "firstOpenOperation": _uuid(operation),
        "installationDigest": _exact(terminal["artifactDigest"], r"sha256:[a-f0-9]{64}"),
        "catalogRequest": _uuid(captured.request_id),
        "beforeRelease": {
            "finalNameAbsent": True,
            "podUid": _uuid(writer.uid),
            "containerIdentityDigest": container_digest,
            "claimUid": _uuid(mount["claimUid"]),
            "volumeUid": _uuid(mount["volumeUid"]),
            "directoryDevice": _device(mount["device"]),
            "directoryInode": _positive_decimal(mount["inode"]),
        },
        "completedReadback": {
            "fileDevice": _device(ready.device),
            "fileInode": _positive_decimal(ready.inode),
            "linkCount": 1,
            "digest": _exact(captured.digest, r"sha256:[a-f0-9]{64}"),
        },
    }
    serialized = json.dumps(receipt, sort_keys=True, separators=(",", ":")) + "\n"
    if len(serialized) > 2048:
        raise ValueError("Catalog provenance receipt overflow")
    with NamedTemporaryFile(dir=root) as output:
        output.write(serialized.encode("ascii"))
        output.flush()
        os.link(output.name, root / RECEIPT_NAME, follow_symlinks=False)
