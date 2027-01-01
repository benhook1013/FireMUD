#!/usr/bin/env python3
"""CI's Smoke: install the first walk in a new cluster, then sign in, PLAY, LOOK and MOVE over Telnet and a browser.

It is the install tool with two differences: the creator's terms are a fixed test text that this
program accepts by itself, and the walk leaves out the restart. So it runs only in CI, where the
cluster is thrown away.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

import first_walk_content as world_content
import first_walk_layout as layout
from first_walk_install import FirstWalkInstall
from first_walk_proof import smoke_proof
from first_walk_state import install_lock, private_folder
from kind_native_backing import require, write_private

_DOCUMENT = "Automated test terms. No person agrees to anything here, and this world is deleted after the test.\n"
_TERMS = {
    "operatorLegalIdentity": "FireMUD automated test", "operatorIdentityVersion": 1,
    "effectiveAt": "2026-01-01T00:00:00Z", "publicationEvidenceReference": "test:not-published",
    "noticeEvidenceReference": "test:no-notice", "adultStatement": "This is an automated test, not a person.",
    "adultStatementPolicyReference": "test:no-policy", "adultStatementPolicyVersion": 1,
}
_PROBLEM = re.compile(r"\s(?:WARN|ERROR)\s.*?\]\s+(\S+)\s+:")
_CAUSE = re.compile(r"^(?:Caused by: )?((?:[a-z][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error))\b")


class StepClock:
    """Prints how long each step took, on success too, so that a slower step is visible."""

    def __init__(self, *, clock=time.monotonic, write=print):
        self._clock, self._write = clock, write
        self._start = self._last = clock()

    def __call__(self, text):
        now = self._clock()
        self._write(f"[{now - self._start:6.0f}s +{now - self._last:4.0f}s] {text}", flush=True)
        self._last = now


class SmokeInstall(FirstWalkInstall):
    def step_walk(self):
        self.ensure_registered()
        with self.answering() as attestor:
            return {"sessions": smoke_proof(
                self.cluster, self.keys, route=world_content.route(self._content()), playing=attestor.play)}


def problems(log):
    """What went wrong by class name only: a raw message could hold a password of this run."""
    found = {}
    for line in log.splitlines():
        if match := _PROBLEM.search(line) or _CAUSE.match(line):
            found[match[1]] = found.get(match[1], 0) + 1
    return found


def report_failure(cluster, out):
    """Show each Pod's state and the classes that logged a problem."""
    for name in (*layout.BACKING, *layout.SERVICES):
        try:
            pods = json.loads(cluster.read("get", "pods", "-l", f"app={name}", "-o", "json"))["items"]
            for pod in pods:
                states = [{"ready": row["ready"], "restarts": row["restartCount"], "state": sorted(row["state"])}
                          for row in pod["status"].get("containerStatuses", [])]
                try:
                    log = cluster.read("logs", pod["metadata"]["name"], "-c", name, "--tail=2000", "--limit-bytes=1048576")
                except (RuntimeError, ValueError, KeyError, subprocess.SubprocessError):
                    out(f"{name}: {json.dumps(states)} (log unavailable)")
                    continue
                out(f"{name}: {json.dumps(states)} {json.dumps(problems(log))}")
        except (RuntimeError, ValueError, KeyError, subprocess.SubprocessError):
            out(f"{name}: its state can't be read")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, required=True, help="new, owner-only folder outside every checkout")
    parser.add_argument("--kind", type=Path, required=True, help="absolute path of the kind program")
    options = parser.parse_args(argv)
    require(os.environ.get("GITHUB_ACTIONS") == "true",
            "Smoke accepts test terms by itself, so it runs only in CI; use first_walk_install.py")
    folder = private_folder(options.folder)
    with install_lock(folder):
        facts, document = folder / "smoke-terms.json", folder / "smoke-terms.txt"
        write_private(facts, json.dumps(_TERMS))
        write_private(document, _DOCUMENT)
        clock = StepClock()
        tool = SmokeInstall(folder, argparse.Namespace(
            kind=options.kind, creator_terms=facts, creator_terms_document=document,
            characters=("Ash", "Bryn"), world_content=None, accept_creator_terms=True, new_launch=False, release=None), out=clock)
        try:
            tool.install()
        except Exception as failure:  # noqa: BLE001 -- every failure is reported by its class
            clock(f"Smoke failed: {failure if isinstance(failure, (RuntimeError, ValueError)) else type(failure).__name__}")
            if tool.cluster is not None:
                report_failure(tool.cluster, clock)
            return 1
        clock(json.dumps(tool.journal.receipt("walk")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
