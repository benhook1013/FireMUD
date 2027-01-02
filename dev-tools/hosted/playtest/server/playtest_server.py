#!/usr/bin/env python3
"""Keep one FireMUD playtest server on current develop.

`tick` runs as root from a timer. While nobody is playing it installs a newer release and takes the daily
backup. It also gives HAProxy a renewed certificate. `open` is the game's own service, run as its user.
`retry` lets `tick` try again after a person has looked at a stop. See README.md.
"""

import argparse
import base64
import fcntl
import hashlib
import json
import os
import re
import shutil
import ssl
import subprocess
import sys
import tempfile
import time
from pathlib import Path

CONFIG = Path("/etc/firemud-playtest/server.json")
REGISTRY = "ghcr.io/benhook1013"
POINTER = f"{REGISTRY}/firemud-playable-release:develop"
REPOSITORY = "https://github.com/benhook1013/FireMUD.git"
SCHEMA = "firemud-playable-release/v1"
SOURCE_LABEL = "net.firedevops.firemud.play.source"
HOST = "dev.preview.firedevops.net"
PUBLISHER = "github.com/benhook1013/FireMUD/.github/workflows/runtime-images.yml"
TOOL = "dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py"
GAME_UNIT, WEB_UNIT = "firemud-playtest.service", "firemud-playtest-web.service"
ENTRANCE_UNIT = "haproxy.service"
# HAProxy uses the second one. The first is for a person on the server itself.
TELNET_PORT, TELNET_PROXY_PORT, GATEWAY_PORT = 2323, 2325, 8080
IMAGES = frozenset((
    "account-service", "automation-scripting-service", "entity-management-service", "game-design-service",
    "game-logic-service", "game-session-service", "spring-cloud-gateway", "tcp-proxy-service",
    "world-management-service", "account-jwt-materializer", "firemud-game-session-migration-driver"))
_COMMIT = re.compile(r"[0-9a-f]{40}")
_IMAGE = re.compile(re.escape(REGISTRY) + r"/([a-z0-9-]+)@sha256:[0-9a-f]{64}")
_FREE_BYTES = 8 * 1024 ** 3
_BACKUP_SECONDS = 24 * 3600
_RETRY_SECONDS = 3600
_BUSY_SECONDS = 24 * 3600
_KEEP_LOCAL, _KEEP_REMOTE = 7, 14
_STAMP = re.compile(r"\d{8}T\d{6}Z")
_SEALED = re.compile(rf"firemud-playtest-({_STAMP.pattern})\.tar\.age")
_SIGNATURE = ".sig"
_BACKING = ("postgres", "redis", "redis-cache")

# What the install tool's exit codes mean for `update`.
UPDATED, FIXABLE, NEEDS_NEW_WORLD, ROLLED_BACK = 0, 1, 10, 20
# Also from `backup` and `play`: Coordination Redis has lost data, so nobody can play until a backup is restored.
# firemud-playtest.service names it too, so that systemd doesn't start the game again.
LOST_DATA = 40


class Stopped(RuntimeError):
    """A reason to leave everything as it is, in words that hold no secret."""


def require(condition, reason):
    if not condition:
        raise Stopped(reason)


def run(command, *, check=True, **options):
    """Output goes to the journal unless captured. A failure names the program, never its arguments."""
    result = subprocess.run([str(part) for part in command], text=True, check=False, **options)
    require(not check or result.returncode == 0, f"{Path(str(command[0])).name} failed ({result.returncode})")
    return result


def output(command, **options):
    return run(command, stdout=subprocess.PIPE, **options).stdout.strip()


def sync(path):
    handle = os.open(path, os.O_RDONLY)
    try:
        os.fsync(handle)
    finally:
        os.close(handle)


def replace(new, path):
    """Once this returns, a power cut can't bring back the old content or leave an empty file."""
    sync(new)
    os.replace(new, path)
    sync(Path(path).parent)


def write_atomic(path, text, mode=0o600):
    path = Path(path)
    handle, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as file:
            os.fchmod(file.fileno(), mode)
            file.write(text)
        replace(name, path)
    except BaseException:
        Path(name).unlink(missing_ok=True)
        raise


def outdated(names, keep):
    """Backups before the newest `keep`, and their signatures. A name of another kind is never among them."""
    names = sorted(names)
    kept = [name for name in names if _SEALED.fullmatch(name)][-keep:]
    return [name for name in names if kept and _SEALED.fullmatch(name.removesuffix(_SIGNATURE)) and name < kept[0]]


def read_release(text):
    release = json.loads(text)
    require(isinstance(release, dict) and set(release) == {"schema", "commit", "images"}
            and release["schema"] == SCHEMA, "The release file has another format")
    require(isinstance(release["commit"], str) and _COMMIT.fullmatch(release["commit"]),
            "The release names no commit")
    images = release["images"]
    require(isinstance(images, dict) and set(images) == IMAGES, "The release doesn't hold the expected images")
    for name, reference in images.items():
        match = _IMAGE.fullmatch(reference) if isinstance(reference, str) else None
        require(match and match[1] == name, f"The release has no exact image for {name}")
    return release


def release_record(release, web):
    """A separate recorded service receipt identity and exact published web image."""
    recorded = read_release(json.dumps(release))
    match = _IMAGE.fullmatch(web) if isinstance(web, str) else None
    require(match and match[1] == "firemud-web-client", "The release has no exact web page image")
    encoded = json.dumps(recorded, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return {"manifest": recorded, "serviceRelease": "sha256:" + hashlib.sha256(encoded).hexdigest(),
            "webImage": web}


def release_directory_name(record):
    """A stable unique name for the complete published service and web identity."""
    canonical = release_record(record.get("manifest"), record.get("webImage"))
    require(canonical == record, "The retained release metadata is inconsistent")
    encoded = json.dumps(canonical, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return canonical["manifest"]["commit"] + "-" + hashlib.sha256(encoded).hexdigest()


def recorded_service_match(state, installer_status):
    """Identify which retained records match the service receipt, not web or readiness."""
    observed = recorded_installer_observation(installer_status)
    if observed is None:
        return ()
    commit, identity = observed
    matches = []
    for name in ("installedRelease", "desiredRelease"):
        record = state.get(name)
        if not isinstance(record, dict):
            continue
        try:
            canonical = release_record(record.get("manifest"), record.get("webImage"))
        except (Stopped, TypeError, ValueError):
            continue
        if canonical == record and canonical["manifest"]["commit"] == commit and canonical["serviceRelease"] == identity:
            matches.append(name)
    return tuple(matches)


def with_desired_release(state, release, web):
    """A serializable state value; never replace the installed record during preparation."""
    return {**state, "desiredRelease": release_record(release, web)}


def observed_release_record(state, service_release, web_image):
    """Identify retained records only with both independent exact observations.

    This does not inspect a deployment or attest readiness. A service receipt
    alone cannot distinguish two releases that differ only in their web image.
    """
    if not isinstance(service_release, str) or not isinstance(web_image, str):
        return None
    matches = []
    for key in ("installedRelease", "desiredRelease"):
        record = state.get(key)
        if not isinstance(record, dict):
            continue
        try:
            canonical = release_record(record.get("manifest"), record.get("webImage"))
        except (Stopped, TypeError, ValueError):
            continue
        if (canonical == record and canonical["serviceRelease"] == service_release
                and canonical["webImage"] == web_image):
            matches.append(canonical)
    if matches and all(record == matches[0] for record in matches):
        return matches[0]
    return None


def recorded_installer_observation(status):
    """Read the retained service receipt report, without inferring a live version."""
    if not isinstance(status, str):
        return None
    lines = status.splitlines()
    image_steps = [line for line in lines if line.startswith("images:")]
    versions = [line.removeprefix("version: ") for line in lines if line.startswith("version:")]
    identities = [line.removeprefix("recorded-service-release: ") for line in lines
                  if line.startswith("recorded-service-release:")]
    if (image_steps != ["images: DONE"] or len(versions) != 1 or len(identities) != 1
            or not _COMMIT.fullmatch(versions[0]) or not re.fullmatch(r"sha256:[0-9a-f]{64}", identities[0])):
        return None
    # An interrupted installer operation leaves the receipt as history only.
    if any(line.startswith(("update: was cut off", "backup: was cut off", "restore: incomplete"))
           for line in lines):
        return None
    return versions[0], identities[0]


def match_release_observation(state, installer_status, independently_observed_web=None):
    """Match the recorded installer report and authoritative web observation.

    A desired web configuration is not an observation. Until a caller has
    an independent web-image receipt, the complete release remains unknown.
    """
    observed = recorded_installer_observation(installer_status)
    if observed is None:
        return None
    commit, service_release = observed
    result = observed_release_record(state, service_release, independently_observed_web)
    return result if result is not None and result["manifest"]["commit"] == commit else None


def image_id(reference):
    found = run(["docker", "image", "inspect", "--format", "{{.Id}}", reference], check=False,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    identifier = found.stdout.strip()
    return identifier if not found.returncode and re.fullmatch(r"sha256:[0-9a-f]{64}", identifier) else None


def observed_owned_web_image(retained_web_images):
    """Read the fixed web unit's running container and match its exact retained image.

    The unit's selected WEB_IMAGE is not proof. Compare the container's own
    pinned reference and image ID with the local immutable digest reference.
    No readiness, installation or authorization decision is made here.
    """
    expected = set()
    for reference in retained_web_images:
        match = _IMAGE.fullmatch(reference) if isinstance(reference, str) else None
        if match and match[1] == "firemud-web-client":
            expected.add(reference)
    if not expected:
        return None
    try:
        found = run(["docker", "container", "inspect", "--format",
                     "{{.Name}} {{.State.Running}} {{.Config.Image}} {{.Image}}", "firemud-playtest-web"],
                    check=False, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        if found.returncode:
            return None
        fields = found.stdout.strip().split()
        if len(fields) != 4:
            return None
        name, running, reference, identifier = fields
        if (name != "/firemud-playtest-web" or running != "true" or reference not in expected
                or not re.fullmatch(r"sha256:[0-9a-f]{64}", identifier)):
            return None
        return reference if image_id(reference) == identifier else None
    except (OSError, subprocess.SubprocessError):
        return None


def observe_owned_release_record(state, installer_status):
    """Combine an already collected installer report with independent web evidence."""
    if recorded_installer_observation(installer_status) is None:
        return None
    records = (state.get("installedRelease"), state.get("desiredRelease"))
    retained_web_images = [record.get("webImage") for record in records if isinstance(record, dict)]
    return match_release_observation(state, installer_status, observed_owned_web_image(retained_web_images))


def installer_tag(name, commit):
    return f"firemud-playable-dev-{name}:{commit}"


class Server:
    def __init__(self, config, *, now=time.time):
        self.root = Path(config["root"])
        self.uid, self.gid, self.docker_gid = config["uid"], config["gid"], config["dockerGid"]
        self.python = config["python"]
        self.certificate = config["certificateSecret"]  # namespace/name in k3s
        self.recipient = config["backupRecipient"]
        self.signing_key = config["backupSigningKey"]
        self.remote = config["backupRemote"]
        self.folder = self.root / "world"
        self.releases = self.root / "releases"
        self.source = self.root / "source.git"
        self.current = self.root / "current"
        self.backups = self.root / "backups"
        self.entrance_certificate = self.root / "entrance.pem"
        self.public = self.root / "public"
        self.state_file = self.root / "state.json"
        self.now = now
        self.state = json.loads(self.state_file.read_text(encoding="utf-8")) if self.state_file.exists() else {}

    # State. `blocked` stops every change until a person runs `retry`.

    def save(self, **changes):
        self.state.update(changes)
        self.state = {key: value for key, value in self.state.items() if value is not None}
        write_atomic(self.state_file, json.dumps(self.state, indent=2, sort_keys=True) + "\n", 0o644)
        self.publish_status()

    def publish_status(self):
        """Public: only commits of a public repository, times and one fixed word."""
        pending_selection = (self.state.get("desiredRelease") and self.state.get("desiredDirectory")
                             and self.state.get("selectedDirectory") == self.state["desiredDirectory"]
                             and self.state.get("installedRelease") != self.state["desiredRelease"])
        state = (self.state.get("blocked") or ((self.state.get("starting") or pending_selection) and "starting")
                 or (self.state.get("newWorld") and "needs-new-world")
                 or (self.state.get("failed") and "update-failed") or "ok")
        recorded = self.state.get("installedRelease")
        status = {
            "commit": recorded["manifest"]["commit"] if recorded else self.state.get("commit"),
            "updatedAt": self.state.get("installedUpdatedAt", self.state.get("updatedAt")) if recorded else self.state.get("updatedAt"),
            "backupAt": self.state.get("backup"), "waitingCommit": self.state.get("waiting"), "state": state,
        }
        write_atomic(self.public / "status.json", json.dumps(status, sort_keys=True) + "\n", 0o644)

    # The install tool, always from the checkout of the installed commit, never as root.

    def tool(self, checkout, *arguments, **options):
        environment = {
            "PATH": "/usr/local/bin:/usr/bin:/bin", "HOME": str(self.root / "home"), "LANG": "C.UTF-8",
            "PYTHONDONTWRITEBYTECODE": "1",
            # The checkout belongs to root, and Git refuses another user's checkout otherwise.
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "safe.directory", "GIT_CONFIG_VALUE_0": str(Path(checkout).resolve()),
            "GIT_OPTIONAL_LOCKS": "0",
        }
        command = [self.python, Path(checkout) / TOOL, arguments[0], "--folder", self.folder, *arguments[1:]]
        return run(command, check=False, cwd=checkout, env=environment, umask=0o077,
                   user=self.uid, group=self.gid, extra_groups=[self.docker_gid], **options)

    def installed_version(self, checkout):
        """The commit that the install tool itself wrote down, or None when it can't say."""
        found = re.findall(r"^version: ([0-9a-f]{40})$",
                           self.tool(checkout, "status", stdout=subprocess.PIPE).stdout, re.MULTILINE)
        return found[0] if len(found) == 1 else None

    def playing(self):
        """Whether to wait for the people connected now.

        A connection needs no sign-in, so a stranger could hold one open for ever. After a day in which
        somebody was connected at every look, updates and backups go ahead anyway.
        """
        connected, since = self.connections(), self.state.get("busySince")
        if not connected:
            if since is not None:
                self.save(busySince=None)
            return False
        if since is None:
            since = self.now()
            self.save(busySince=since)
        return self.now() - since < _BUSY_SECONDS

    @staticmethod
    def connections():
        ports = " or ".join(f"sport = :{port}" for port in (TELNET_PORT, TELNET_PROXY_PORT, GATEWAY_PORT))
        connections = output(["ss", "-Htn", "state", "established", f"( {ports} )"])
        return len(connections.splitlines())

    # Releases

    def fetch_release(self):
        """The newest published release. Its publisher is proven before anything in it is read."""
        run(["docker", "pull", "--quiet", POINTER], stdout=subprocess.DEVNULL)
        exact = output(["docker", "image", "inspect", "--format", "{{index .RepoDigests 0}}", POINTER])
        match = _IMAGE.fullmatch(exact)
        require(match and match[1] == "firemud-playable-release", "The release image has no exact digest")
        # Anyone who can write packages can move the tag, but only that workflow on develop can sign.
        run(["gh", "attestation", "verify", f"oci://{exact}", "--repo", "benhook1013/FireMUD", "--bundle-from-oci",
             "--signer-workflow", PUBLISHER, "--source-ref", "refs/heads/develop",
             "--predicate-type", "https://slsa.dev/provenance/v1", "--deny-self-hosted-runners"],
            stdout=subprocess.DEVNULL)
        with tempfile.TemporaryDirectory(dir=self.root) as work:
            container = output(["docker", "create", exact, "none"])
            try:
                for name in ("release.json", "web-client"):
                    run(["docker", "cp", "--quiet", f"{container}:/{name}", Path(work) / name],
                        stdout=subprocess.DEVNULL)
            finally:
                run(["docker", "rm", container], stdout=subprocess.DEVNULL)
            text = (Path(work) / "release.json").read_text(encoding="utf-8")
            web = (Path(work) / "web-client").read_text(encoding="utf-8").strip()
        release = read_release(text)
        match = _IMAGE.fullmatch(web)
        require(match and match[1] == "firemud-web-client", "The release has no exact web page image")
        return release, text, web

    def _persist_release_records(self, updated):
        """Save metadata privately without changing the existing public status."""
        if updated != self.state:
            write_atomic(self.state_file, json.dumps(updated, indent=2, sort_keys=True) + "\n", 0o644)
            self.state = updated

    def _release_observation(self, records):
        # The status command already reports the retained installer journal.
        # A missing report or web observation cannot establish a new record.
        try:
            status = self.tool(self.current / "checkout", "status", stdout=subprocess.PIPE)
            if status.returncode:
                return None
            return observe_owned_release_record(records, status.stdout)
        except (Stopped, OSError, ValueError, subprocess.SubprocessError):
            return None

    def retain_desired_release(self, release, web):
        """Before overwriting candidate metadata, retain any old installed metadata separately."""
        updated = with_desired_release(self.state, release, web)
        installed = self.state.get("commit")
        if (not self.state.get("installedRelease") and not self.state.get("previousReleaseMetadata")
                and isinstance(installed, str) and _COMMIT.fullmatch(installed)):
            folder = self.current.resolve()
            try:
                previous = self.release_at(folder)
                if previous["manifest"]["commit"] == installed:
                    # Retain these bytes even when a legacy installation
                    # cannot yet supply an exact recorded service receipt.
                    updated["previousReleaseMetadata"] = previous
                    observed = self._release_observation({"installedRelease": previous})
                    if observed == previous:
                        updated["installedRelease"] = previous
                        updated["installedDirectory"] = folder.name
                        updated["installedUpdatedAt"] = self.state.get("updatedAt")
            except (Stopped, OSError, ValueError, TypeError, KeyError):
                pass
        self._persist_release_records(updated)

    def refresh_recorded_release(self):
        """Only an independently matched observation may advance recorded release metadata."""
        if not self.state.get("desiredRelease"):
            return
        candidates = dict(self.state)
        if not candidates.get("installedRelease"):
            candidates["installedRelease"] = candidates.get("previousReleaseMetadata")
        observed = self._release_observation(candidates)
        if not observed or observed["manifest"]["commit"] != self.state.get("commit"):
            return
        updated = dict(self.state)
        if observed == self.state.get("desiredRelease"):
            current = self.current.resolve()
            if (current.name != self.state.get("desiredDirectory")
                    or self.release_at(current) != observed):
                return
            previous = self.state.get("installedRelease")
            if previous and previous != observed:
                updated["previousReleaseMetadata"] = previous
            updated["installedRelease"] = observed
            updated["installedUpdatedAt"] = self.state.get("updatedAt")
            if updated.get("desiredDirectory"):
                updated["installedDirectory"] = updated.pop("desiredDirectory")
            updated.pop("desiredRelease", None)
        elif not updated.get("installedRelease") and observed == updated.get("previousReleaseMetadata"):
            current = self.current.resolve()
            if current.parent != self.releases.resolve() or self.release_at(current) != observed:
                return
            updated["installedRelease"] = observed
            updated["installedDirectory"] = current.name
            updated["installedUpdatedAt"] = self.state.get("updatedAt")
        changed = updated != self.state
        self._persist_release_records(updated)
        if changed:
            self.publish_status()

    def release_at(self, target):
        """Read the exact retained release, with a directory name that binds its source and identity."""
        require(target.parent.resolve() == self.releases.resolve() and not target.is_symlink(),
                "The release directory is outside its owner")
        record = release_record(read_release((target / "release.json").read_text(encoding="utf-8")),
                                (target / "web-client").read_text(encoding="utf-8").strip())
        require(target.name in (record["manifest"]["commit"], release_directory_name(record)),
                "The retained release directory names another release")
        return record

    def target_for_release(self, record):
        """Keep an existing commit directory immutable; a replacement gets a distinct identity directory."""
        legacy = self.releases / record["manifest"]["commit"]
        exact = self.releases / release_directory_name(record)
        if exact.exists() or exact.is_symlink():
            require(not exact.is_symlink(), "The retained release identity conflicts")
            if (exact / "release.json").exists():
                require(self.release_at(exact) == record, "The retained release identity conflicts")
            else:
                require(exact.name not in (self.state.get("selectedDirectory"), self.state.get("installedDirectory"))
                        and self.current.resolve() != exact.resolve(), "The installed release metadata is incomplete")
            return exact
        if not legacy.exists() and not legacy.is_symlink():
            return legacy
        if (legacy / "release.json").exists():
            if self.release_at(legacy) == record:
                return legacy
            return exact
        # Never overwrite an existing commit directory to prepare a different artifact set.
        return exact

    def records_for_commit(self, commit):
        require(_COMMIT.fullmatch(commit), "The release names no commit")
        found = []
        for target in self.releases.iterdir():
            if (target.name == commit or re.fullmatch(commit + r"-[0-9a-f]{64}", target.name)) and (
                target / "release.json"
            ).exists():
                found.append((target, self.release_at(target)))
        return found

    def selected_release(self, target):
        """The existing game selection guard is still tied to state and exact owned directory."""
        require(target.parent.resolve() == self.releases.resolve(), "The installed version isn't certain")
        selected = self.state.get("selectedDirectory", self.state.get("commit"))
        require(target.name == selected, "The installed version isn't certain")
        record = self.release_at(target)
        require(record["manifest"]["commit"] == self.state.get("commit"), "The installed version isn't certain")
        if self.state.get("selectedDirectory"):
            # A newly selected record has already been retained before startup.
            require(record in (self.state.get("installedRelease"), self.state.get("desiredRelease"),
                               self.state.get("previousReleaseMetadata")),
                    "The selected release metadata isn't certain")
        return record

    def prepare(self, release, text, web):
        """Everything slow, while the game stays open."""
        commit = release["commit"]
        require(shutil.disk_usage(self.root).free > _FREE_BYTES, "Less than 8 GB of disk space is free")
        # The game's user reads the checkout and its history. The timer's own mask would hide them.
        readable = {"umask": 0o022}
        run(["git", "-C", self.source, "fetch", "--quiet", "origin", "+refs/heads/develop:refs/heads/develop"], **readable)
        ancestor = run(["git", "-C", self.source, "merge-base", "--is-ancestor", commit, "refs/heads/develop"],
                       check=False, stderr=subprocess.DEVNULL)
        require(ancestor.returncode == 0, "The release's commit isn't on develop")
        installed = self.state.get("commit")
        if installed:
            newer = run(["git", "-C", self.source, "merge-base", "--is-ancestor", installed, commit], check=False)
            require(newer.returncode == 0, "The release is older than the installed version")
        for reference in (*release["images"].values(), web):
            run(["docker", "pull", "--quiet", reference], stdout=subprocess.DEVNULL)
            source = output(["docker", "image", "inspect", "--format", f'{{{{index .Config.Labels "{SOURCE_LABEL}"}}}}', reference])
            require(source == commit, "An image in the release was built from another commit")
        # A manual preparation can run while a selected candidate still
        # awaits its complete observation. Its desired record is part of the
        # existing selection and retry contract, not metadata for this work.
        preserve_selected = (self.state.get("desiredRelease") and self.state.get("desiredDirectory")
                             and self.state.get("selectedDirectory") == self.state["desiredDirectory"]
                             and self.state.get("installedRelease") != self.state["desiredRelease"])
        if not preserve_selected:
            self.retain_desired_release(release, web)
        record = release_record(release, web)
        target = self.target_for_release(record)
        if preserve_selected:
            # The new preparation is retained privately, but it is not an
            # installed, desired, or selected release until the existing
            # explicit selection workflow records it as one.
            self._persist_release_records({**self.state, "preparedRelease": record,
                                           "preparedDirectory": target.name})
        else:
            updated = {**self.state, "desiredDirectory": target.name}
            updated.pop("preparedRelease", None)
            updated.pop("preparedDirectory", None)
            self._persist_release_records(updated)
        if not (target / "release.json").exists():
            run(["git", "-C", self.source, "worktree", "remove", "--force", target / "checkout"],
                check=False, stderr=subprocess.DEVNULL)
            shutil.rmtree(target, ignore_errors=True)
            run(["git", "-C", self.source, "worktree", "prune"])
            target.mkdir()
            target.chmod(0o755)
            run(["git", "-C", self.source, "worktree", "add", "--quiet", "--detach", target / "checkout", commit], **readable)
            os.sync()  # `release.json` below says that the checkout is complete, also after a power cut.
            write_atomic(target / "web-client", web + "\n", 0o644)
            write_atomic(target / "release.json", text, 0o644)
        else:
            require(self.release_at(target) == record, "The retained release identity conflicts")
        return target

    def use(self, target):
        """Point the game and the page at one prepared release."""
        record = self.release_at(target)
        link = self.root / "current.new"
        link.unlink(missing_ok=True)
        link.symlink_to(target)
        os.replace(link, self.current)
        write_atomic(self.root / "web.env", f"WEB_IMAGE={record['webImage']}\n", 0o644)

    def update(self):
        """One try. The install tool itself puts the old version back when the new one doesn't work."""
        if self.state.get("newWorld"):
            return
        release, text, web = self.fetch_release()
        commit = release["commit"]
        record = release_record(release, web)
        if record == self.state.get("installedRelease") or record == self.state.get("failedRelease"):
            return
        # Older state did not record artifact identity. Preserve its no-change
        # behavior only when its retained current manifest and web match exactly.
        previous = self.release_at(self.current.resolve())
        if (not self.state.get("installedRelease") and record == previous
                or self.state.get("failedRelease") is None and commit == self.state.get("failed")
                and record == self.state.get("desiredRelease")):
            return
        if record == self.state.get("fixableRelease") and self.now() < self.state.get("fixableUntil", 0):
            return
        if (self.state.get("selectedDirectory") == self.state.get("desiredDirectory")
                and self.state.get("desiredDirectory") and self.state.get("installedRelease") != previous):
            # The candidate was selected for startup but has not been observed
            # as a complete release. Do not overwrite its retained intent.
            return
        # Retire only unneeded candidates before the space check, keeping the installed and waiting releases.
        self.discard_old_releases()
        target = self.prepare(release, text, web)
        if self.playing():
            print("A newer version is ready and waits until nobody is playing")
            self.save(waiting=commit)
            self.discard_old_releases()
            return
        # A restart of the box in the middle leaves this mark, and the next tick then stops for a person.
        # Keep the prior identity independently of the current pointer, and
        # use the installer's retained exact service receipt before and after apply.
        records = {"installedRelease": previous, "desiredRelease": record}
        before = self.tool(target / "checkout", "status", stdout=subprocess.PIPE)
        if before.returncode or "installedRelease" not in recorded_service_match(records, before.stdout):
            self.save(blocked="needs-a-person")
            raise Stopped("The installed release receipt is not available; nothing changed")
        self.save(waiting=commit, changing="update", previousReleaseMetadata=previous,
                  previousDirectory=self.current.resolve().name)
        self.stop_game()
        code = self.tool(target / "checkout", "update", "--release", target / "release.json").returncode
        # A completed installer receipt reports services, not yet the web image.
        # With a web-only replacement, the service receipt matches both records.
        after = self.tool(target / "checkout", "status", stdout=subprocess.PIPE)
        matches = () if after.returncode else recorded_service_match(records, after.stdout)
        if code == LOST_DATA:
            self.stop_for_restore()
        elif "desiredRelease" in matches and (code == UPDATED or code == FIXABLE and matches == ("desiredRelease",)):
            self.use(target)
            self.save(commit=commit, selectedDirectory=target.name,
                      installedUpdatedAt=self.state.get("installedUpdatedAt", self.state.get("updatedAt")),
                      updatedAt=self.stamp(), waiting=None,
                      changing=None, fixable=None, fixableRelease=None, fixableUntil=None, failed=None,
                      failedRelease=None, starting="game-and-page")
            print(f"Selected {commit} for startup")
        elif "installedRelease" not in matches:
            self.save(blocked="needs-a-person")
            raise Stopped(f"The update ended with {code} and the installed version isn't certain; the game stays closed")
        elif code == FIXABLE:
            self.save(changing=None, starting="game", fixable=commit, fixableRelease=record,
                      fixableUntil=self.now() + _RETRY_SECONDS)
            print("The update changed nothing and is tried again in an hour", file=sys.stderr)
        elif code == NEEDS_NEW_WORLD:
            # The old version stays open, with its backups. Later versions hold the same change.
            self.save(changing=None, starting="game", newWorld=True)
            print(f"{commit} can't keep this world, so the old version stays open and updates wait for a person", file=sys.stderr)
        elif code == ROLLED_BACK:
            # Only this version is skipped: a later one may hold the fix.
            self.save(changing=None, starting="game", waiting=None, failed=commit, failedRelease=record,
                      desiredRelease=None, desiredDirectory=None)
            print(f"{commit} didn't work; the old version is back", file=sys.stderr)
        else:
            self.save(blocked="needs-a-person")
            raise Stopped(f"The update ended with {code}; the game stays closed until a person has looked")
        try:
            self.start_services()
        finally:
            self.remember_backing(target)
        if self.state.get("installedRelease") == record:
            print(f"Now on {commit}")
        self.discard_old_releases()

    def stop_game(self):
        run(["systemctl", "stop", GAME_UNIT])
        # Every connection observed before this point has ended.
        self.save(busySince=None)

    def start_services(self):
        """`starting` is saved with the end of a change and stays until this has worked, so the next tick tries again."""
        starting = self.state.get("starting")
        if not starting:
            # Not before a start: after a restore, systemd still shows how the game ended before it.
            if self.notice_lost_data():
                self.refresh_recorded_release()
            return
        started = run(["systemctl", "start", GAME_UNIT], check=False)
        if started.returncode:
            self.notice_lost_data()
        require(started.returncode == 0, f"systemctl failed ({started.returncode})")
        if starting == "game-and-page":
            run(["systemctl", "restart", WEB_UNIT])
        self.save(starting=None)
        self.refresh_recorded_release()

    def notice_lost_data(self):
        """The game's service has ended with the install tool's own exit code, and systemd leaves it stopped."""
        shown = output(["systemctl", "show", "--property", "ActiveState,ExecMainStatus", GAME_UNIT]).splitlines()
        if {"ActiveState=failed", f"ExecMainStatus={LOST_DATA}"} <= set(shown):
            self.stop_for_restore()
        return "ActiveState=active" in shown

    def stop_for_restore(self):
        self.save(blocked="needs-restore")
        raise Stopped("Coordination Redis has lost data, so nobody can play; restore the last good backup")

    def remember_backing(self, target):
        """The installer also tags three backing images outside release.json. Record their IDs at installation."""
        commit = self.release_at(target)["manifest"]["commit"]
        ids = {name: image_id(installer_tag(name, commit)) for name in _BACKING}
        write_atomic(target / "backing-images.json", json.dumps(ids), 0o644)

    def discard_tags(self, target):
        release = self.release_at(target)["manifest"]
        ids = {name: image_id(reference) for name, reference in release["images"].items()}
        saved = target / "backing-images.json"
        if saved.exists():
            backing = json.loads(saved.read_text(encoding="utf-8"))
            ids.update({name: backing.get(name) for name in _BACKING})
        for name, expected in ids.items():
            alias = installer_tag(name, release["commit"])
            if expected and image_id(alias) == expected:
                run(["docker", "image", "rm", alias], stdout=subprocess.DEVNULL)

    def discard_old_releases(self):
        """Keep what is installed and what is waiting. Only images that a release here named are removed."""
        keep = {self.state.get("commit"), self.state.get("waiting"),
                self.state.get("selectedDirectory"), self.state.get("installedDirectory"),
                self.state.get("desiredDirectory")}
        if self.state.get("desiredRelease"):
            keep.add(self.state.get("previousDirectory"))
        if self.state.get("preparedRelease"):
            keep.add(self.state.get("preparedDirectory"))
        selected = self.current.resolve()
        if selected.parent == self.releases.resolve():
            keep.add(selected.name)
        kept, old, kept_commits = set(), [], set()
        for target in self.releases.iterdir():
            if not re.fullmatch(r"[0-9a-f]{40}(?:-[0-9a-f]{64})?", target.name):
                continue
            images = set()
            if (target / "release.json").exists():
                try:
                    record = self.release_at(target)
                    release = record["manifest"]
                    images = {*release["images"].values(), record["webImage"]}
                except (Stopped, OSError, ValueError, KeyError, TypeError, AttributeError):
                    if target.name in keep:
                        raise
                    # An unreadable retired record cannot authorize image or
                    # worktree removal. Retain it for operator inspection.
                    print(f"Keeping unreadable retired release {target.name}", file=sys.stderr)
                    continue
            if target.name in keep:
                kept |= images
                if images:
                    kept_commits.add(release["commit"])
            else:
                old.append((target, images, release["commit"] if images else None))
        for target, images, commit in old:
            # A same-commit replacement may share tags even when its web image
            # differs. Never remove its aliases while another retained release uses the commit.
            if images and commit not in kept_commits:
                self.discard_tags(target)
            for reference in images - kept:
                run(["docker", "image", "rm", reference], check=False, stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL)
            run(["git", "-C", self.source, "worktree", "remove", "--force", target / "checkout"], check=False)
            shutil.rmtree(target)

    # Certificate

    def renew_certificate(self):
        """HAProxy ends the TLS. A reload keeps the open connections, so this never closes the game."""
        namespace, name = self.certificate.split("/")
        secret = json.loads(output(["k3s", "kubectl", "--namespace", namespace, "get", "secret", name,
                                    "--output", "json"]))["data"]
        pem = "".join(base64.b64decode(secret[item], validate=True).decode("ascii").strip() + "\n"
                      for item in ("tls.crt", "tls.key"))
        # HAProxy also reads the install tool's certificate for TCP Proxy, which `public` replaces.
        edge = "".join((self.folder / "telnet-edge" / name).read_text(encoding="ascii") for name in ("client.pem", "ca.crt"))
        digest = hashlib.sha256((pem + edge).encode()).hexdigest()
        installed = self.entrance_certificate
        if digest == self.state.get("certificate") and installed.exists() and installed.read_text(encoding="ascii") == pem:
            return
        with tempfile.TemporaryDirectory(dir=self.root) as work:
            self.check_certificate(Path(work) / "new.pem", pem)
        write_atomic(installed, pem)
        # Does nothing while HAProxy is stopped: opening the entrance is a person's decision.
        run(["systemctl", "try-reload-or-restart", ENTRANCE_UNIT])
        self.save(certificate=digest)

    def check_internal_certificate(self):
        """The install tool makes them all at once for a year, this one included, and nothing renews them yet."""
        lasts = run(["openssl", "x509", "-in", self.folder / "telnet-edge/ca.crt", "-noout", "-checkend", "5184000"],
                    check=False, stdout=subprocess.DEVNULL)
        require(lasts.returncode == 0, "The game's internal certificates run out within 60 days")

    @staticmethod
    def check_certificate(path, pem):
        """The old one stays in use unless the new one fits its key and this server and lasts two more days."""
        write_atomic(path, pem)
        try:
            ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(path)
        except ssl.SSLError:
            raise Stopped("The new certificate doesn't fit its key") from None
        lasts = run(["openssl", "x509", "-in", path, "-noout", "-checkend", "172800"], check=False, stdout=subprocess.DEVNULL)
        require(lasts.returncode == 0, "The new certificate has expired or is about to")
        named = output(["openssl", "x509", "-in", path, "-noout", "-checkhost", HOST])
        require(named.endswith("does match certificate"), "The new certificate is for another name")

    # Backups

    def back_up(self):
        """Take one a day, also while the uploads fail. A failed upload never closes the game again."""
        due = max(self.state.get("takenTime", 0) + _BACKUP_SECONDS, self.state.get("backupTried", 0) + _RETRY_SECONDS)
        if self.now() >= due and not self.playing():
            self.take_backup()
            self.send_backups()

    def sealed(self):
        return sorted(item.name for item in self.backups.iterdir() if _SEALED.fullmatch(item.name))

    def discard_unencrypted(self):
        """What a cut-off backup left. One run at a time holds the lock, so none of these is still in use."""
        for left in self.backups.iterdir():
            if _STAMP.fullmatch(left.name):
                shutil.rmtree(left)

    def take_backup(self):
        require(shutil.disk_usage(self.backups).free > _FREE_BYTES, "Less than 8 GB of disk space is free")
        stamp = self.stamp()
        folder = self.backups / stamp
        folder.mkdir(mode=0o700)
        os.chown(folder, self.uid, self.gid)
        # A waiting update retains its existing deadline across this temporary backup interruption.
        update_wait_since = self.state.get("busySince") if self.state.get("waiting") else None
        self.save(changing="backup", backupTried=self.now())
        self.stop_game()
        code = self.tool(self.current / "checkout", "backup", "--to", folder).returncode
        self.save(changing=None, starting="game", busySince=update_wait_since)
        try:
            if code == LOST_DATA:
                self.stop_for_restore()
            try:
                self.start_services()
            finally:
                # A completed backup remains useful even if the game fails to restart.
                if code == 0:
                    self.seal(stamp)
                    self.save(takenTime=self.now())
            require(code == 0, f"The backup ended with {code}")
        finally:
            shutil.rmtree(folder)
        for old in outdated((item.name for item in self.backups.iterdir()), _KEEP_LOCAL):
            (self.backups / old).unlink()

    def seal(self, stamp):
        """Encrypt it for a key that this server doesn't have, together with the version that a restore needs.

        Anyone can encrypt for that key, so the signature is what shows that a backup came from this server.
        """
        partial = self.backups / "unfinished"
        partial.unlink(missing_ok=True)
        tar = subprocess.Popen(["tar", "--create", "--zstd", "--directory", str(self.backups), stamp,
                                "--directory", str(self.current.resolve()), "release.json"], stdout=subprocess.PIPE)
        age = subprocess.run(["age", "--recipient", self.recipient, "--output", str(partial)], stdin=tar.stdout, check=False)
        tar.stdout.close()
        require(tar.wait() == 0 and age.returncode == 0, "The backup could not be encrypted")
        partial.chmod(0o600)
        signature = self.backups / f"unfinished{_SIGNATURE}"
        signature.unlink(missing_ok=True)  # `ssh-keygen` would ask before it writes over one.
        run(["ssh-keygen", "-q", "-Y", "sign", "-f", self.signing_key, "-n", "firemud-backup", partial])
        name = f"firemud-playtest-{stamp}.tar.age"
        replace(signature, self.backups / f"{name}{_SIGNATURE}")
        replace(partial, self.backups / name)

    def send_backups(self):
        waiting = [name for name in self.sealed() if _SEALED.fullmatch(name)[1] > self.state.get("backup", "")]
        for name in waiting:
            files = f"{name}{_SIGNATURE}", name
            for file in files:
                run(["rclone", "copyto", self.backups / file, f"{self.remote}/{file}"])
            listed = json.loads(output(["rclone", "lsjson", "--files-only", self.remote]))
            remote = {item["Name"]: item["Size"] for item in listed}
            require(all(remote.get(file) == (self.backups / file).stat().st_size for file in files),
                    "The uploaded backup isn't complete")
            self.save(backup=_SEALED.fullmatch(name)[1], trimRemote=True)

    def trim_remote(self):
        """A verified upload can happen while the game is closed. Deletion waits for a healthy tick."""
        if not self.state.get("trimRemote") or not self.notice_lost_data():
            return
        listed = json.loads(output(["rclone", "lsjson", "--files-only", self.remote]))
        remote = {item["Name"] for item in listed}
        pairs = [name for name in remote if _SEALED.fullmatch(name) and f"{name}{_SIGNATURE}" in remote]
        require(f"firemud-playtest-{self.state['backup']}.tar.age" in pairs, "The latest remote backup is missing")
        for old in outdated(pairs, _KEEP_REMOTE):
            for file in (old, f"{old}{_SIGNATURE}"):
                run(["rclone", "deletefile", f"{self.remote}/{file}"])
        self.save(trimRemote=None)

    def stamp(self):
        return time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(self.now()))

    # Commands

    def tick(self):
        failures = []
        self.attempt(self.discard_unencrypted, failures)
        # Also while everything else waits for a person: a reload of HAProxy can't harm the game.
        self.attempt(self.renew_certificate, failures)
        # The same goes for finished backups, and a full disk or a stopped game must not keep them here.
        self.attempt(self.send_backups, failures)
        if self.state.get("changing"):
            self.save(blocked=self.state.get("blocked") or "needs-a-person")
        if self.state.get("blocked"):
            failures.append(f"Stopped for a person ({self.state['blocked']}); see README.md, then run `retry`")
            raise Stopped("; ".join(failures))
        require(self.state.get("commit"), "The game isn't installed yet")
        for step in (self.start_services, self.back_up, self.update, self.check_internal_certificate):
            self.attempt(step, failures)
            if any(self.state.get(mark) for mark in ("changing", "blocked", "starting")):
                break
        if not failures:
            self.trim_remote()
        self.publish_status()
        require(not failures, "; ".join(failures))

    @staticmethod
    def attempt(step, failures):
        try:
            step()
        except (Stopped, OSError, ValueError, KeyError) as failure:
            failures.append(str(failure) if isinstance(failure, Stopped) else type(failure).__name__)

    def adopt(self, commit):
        """After the first installation by hand: this is the version that is installed."""
        records = self.records_for_commit(commit)
        require(records, "Prepare that release first")
        if len(records) == 1:
            target, record = records[0]
        else:
            current = self.current.resolve()
            matches = [(path, record) for path, record in records if path == current
                       and self._release_observation({"installedRelease": record}) == record]
            require(len(matches) == 1, "The requested commit names several releases; the installed release isn't certain")
            target, record = matches[0]
        replacing = self.state.get("commit") and self.current.resolve() != target.resolve()
        self.remember_backing(target)
        self.use(target)
        self.save(commit=commit, selectedDirectory=target.name, desiredRelease=record, desiredDirectory=target.name,
                  updatedAt=self.stamp(), waiting=None, busySince=None,
                  starting="game-and-page" if replacing else self.state.get("starting"))

    def retry(self):
        """After a cut-off update the tool may already have the new version, while `current` is still the old one."""
        commit = self.state.get("commit")
        current = self.current.resolve()
        selected = self.release_at(current) if commit else None
        prior_name = self.state.get("installedDirectory") or self.state.get("previousDirectory")
        prior_path = self.releases / prior_name if prior_name else current
        prior = self.release_at(prior_path) if selected else None
        desired_name = self.state.get("desiredDirectory")
        desired_path = self.releases / desired_name if desired_name else None
        desired = self.state.get("desiredRelease")
        if desired_path and desired and (desired_path / "release.json").exists():
            require(self.release_at(desired_path) == desired, "The desired release metadata isn't certain")
        else:
            desired_path, desired = None, None
        checkout = (desired_path or current) / "checkout"
        report = self.tool(checkout, "status", stdout=subprocess.PIPE) if selected else None
        if report is not None and not report.returncode:
            records = {"installedRelease": prior, "desiredRelease": desired}
            matches = recorded_service_match(records, report.stdout)
            if matches == ("desiredRelease",):
                target, record = desired_path, desired
            elif matches == ("installedRelease",):
                target, record = prior_path, prior
            elif matches == ("installedRelease", "desiredRelease"):
                if prior == desired:
                    target, record = ((current, selected) if selected == prior else (prior_path, prior))
                else:
                    observed = observe_owned_release_record(records, report.stdout)
                    require(observed is not None, "The installed version isn't certain; look at the install tool's status first")
                    target, record = ((prior_path, prior) if observed == prior else (desired_path, desired))
            else:
                # Old status producers can confirm an unchanged legacy selection only.
                versions = re.findall(r"^version: ([0-9a-f]{40})$", report.stdout, re.MULTILINE)
                require(not desired and selected and current.name == commit and versions == [commit],
                        "The installed version isn't certain; look at the install tool's status first")
                target, record = current, selected
            if target != current or record["manifest"]["commit"] != commit or self.state.get("selectedDirectory", current.name) != target.name:
                self.remember_backing(target)
                self.use(target)
                commit = record["manifest"]["commit"]
                self.save(commit=commit, selectedDirectory=target.name, desiredRelease=record,
                          desiredDirectory=target.name, updatedAt=self.stamp(), waiting=None,
                          starting="game-and-page")
        elif selected:
            raise Stopped("The installed version isn't certain; look at the install tool's status first")
        # An update that ended without a clear result has stopped the game's service, so start it in any case.
        self.save(blocked=None, changing=None, newWorld=None, failed=None, backupTried=None, fixable=None,
                  failedRelease=None, fixableRelease=None, fixableUntil=None,
                  starting=self.state.get("starting") or (commit and "game"))
        self.start_services()

    def open(self):
        """The game's service. The tool itself starts the stopped node and registers the game after a restart."""
        # systemd tries again every half minute, so the game opens by itself after `retry`.
        require(not self.state.get("changing") and not self.state.get("blocked"), "The game stays closed for a person")
        target = self.current.resolve()
        self.selected_release(target)
        checkout = target / "checkout"
        os.chdir(checkout)
        environment = {**os.environ, "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "safe.directory",
                       "GIT_CONFIG_VALUE_0": str(checkout)}
        os.execve(self.python, [self.python, str(checkout / TOOL), "play", "--folder", str(self.folder), "--service",
                                "--telnet-port", str(TELNET_PORT), "--telnet-proxy-port", str(TELNET_PROXY_PORT),
                                "--gateway-port", str(GATEWAY_PORT)], environment)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("tick", "prepare", "retry", "open"):
        commands.add_parser(name)
    commands.add_parser("adopt").add_argument("commit")
    options = parser.parse_args(argv)
    try:
        config = json.loads(CONFIG.read_text(encoding="utf-8"))
        if options.command == "open":
            Server(config).open()
            return 0
        with open(Path(config["root"]) / "lock", "w", encoding="utf-8") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise Stopped("Another run is still busy") from None
            server = Server(config)  # Reads the state, which another run may change until here.
            if options.command == "tick":
                server.tick()
            elif options.command == "prepare":
                print(server.prepare(*server.fetch_release()))
            elif options.command == "adopt":
                server.adopt(options.commit)
            else:
                server.retry()
    except (Stopped, OSError, ValueError, KeyError) as failure:
        print(f"Stopped: {failure if isinstance(failure, Stopped) else type(failure).__name__}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
