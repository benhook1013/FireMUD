#!/usr/bin/env python3
"""Keep one FireMUD playtest server on current develop.

`tick` runs as root from a timer: it installs a newer release, takes the daily backup and hands over a
renewed certificate, but only while nobody is playing. `open` is the game's own service, run as its user.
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
TOOL = "dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py"
NODE = "firemud-playable-dev-control-plane"
GAME_UNIT, WEB_UNIT = "firemud-playtest.service", "firemud-playtest-web.service"
TELNET_PORT, GATEWAY_PORT = 2323, 8080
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
_KEEP_LOCAL, _KEEP_REMOTE = 1, 14

# What the install tool's exit codes mean for `update`.
UPDATED, FIXABLE, NEEDS_NEW_WORLD, ROLLED_BACK = 0, 1, 10, 20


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


def write_atomic(path, text, mode=0o600):
    path = Path(path)
    handle, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as file:
            os.fchmod(file.fileno(), mode)
            file.write(text)
            file.flush()
            os.fsync(file.fileno())
        os.replace(name, path)
    except BaseException:
        Path(name).unlink(missing_ok=True)
        raise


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


class Server:
    def __init__(self, config, *, now=time.time):
        self.root = Path(config["root"])
        self.uid, self.gid, self.docker_gid = config["uid"], config["gid"], config["dockerGid"]
        self.python = config["python"]
        self.origin = config["origin"]
        self.certificate = config["certificateSecret"]  # namespace/name in k3s
        self.recipient = config["backupRecipient"]
        self.remote = config["backupRemote"]
        self.folder = self.root / "world"
        self.releases = self.root / "releases"
        self.source = self.root / "source.git"
        self.current = self.root / "current"
        self.backups = self.root / "backups"
        self.telnet = self.root / "telnet"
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
        state = (self.state.get("blocked") or (self.state.get("newWorld") and "needs-new-world")
                 or (self.state.get("failed") and "update-failed") or "ok")
        status = {
            "commit": self.state.get("commit"), "updatedAt": self.state.get("updatedAt"),
            "backupAt": self.state.get("backup"), "waitingCommit": self.state.get("waiting"), "state": state,
        }
        write_atomic(self.public / "status.json", json.dumps(status, sort_keys=True) + "\n", 0o644)

    # The install tool, always from the checkout of the installed commit, never as root.

    def tool(self, checkout, *arguments):
        environment = {
            "PATH": "/usr/local/bin:/usr/bin:/bin", "HOME": str(self.root / "home"), "LANG": "C.UTF-8",
            "PYTHONDONTWRITEBYTECODE": "1",
            # The checkout belongs to root, so that the game's user can't change what runs next.
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "safe.directory", "GIT_CONFIG_VALUE_0": "*",
            "GIT_OPTIONAL_LOCKS": "0",
        }
        command = [self.python, Path(checkout) / TOOL, arguments[0], "--folder", self.folder, *arguments[1:]]
        return run(command, check=False, cwd=checkout, env=environment, umask=0o077,
                   user=self.uid, group=self.gid, extra_groups=[self.docker_gid]).returncode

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
        connections = output(["ss", "-Htn", "state", "established",
                              f"( sport = :{TELNET_PORT} or sport = :{GATEWAY_PORT} )"])
        return len(connections.splitlines())

    # Releases

    def fetch_release(self):
        """The newest published release, or None when it is already installed."""
        run(["docker", "pull", "--quiet", POINTER], stdout=subprocess.DEVNULL)
        with tempfile.TemporaryDirectory(dir=self.root) as work:
            container = output(["docker", "create", POINTER, "none"])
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

    def prepare(self, release, text, web):
        """Everything slow, while the game stays open."""
        commit = release["commit"]
        require(shutil.disk_usage(self.root).free > _FREE_BYTES, "Less than 8 GB of disk space is free")
        run(["git", "-C", self.source, "fetch", "--quiet", "origin", "+refs/heads/develop:refs/heads/develop"])
        ancestor = run(["git", "-C", self.source, "merge-base", "--is-ancestor", commit, "refs/heads/develop"],
                       check=False, stderr=subprocess.DEVNULL)
        require(ancestor.returncode == 0, "The release's commit isn't on develop")
        installed = self.state.get("commit")
        if installed:
            newer = run(["git", "-C", self.source, "merge-base", "--is-ancestor", installed, commit], check=False)
            require(newer.returncode == 0, "The release is older than the installed version")
        for reference in (*release["images"].values(), web):
            run(["docker", "pull", "--quiet", reference], stdout=subprocess.DEVNULL)
        target = self.releases / commit
        if not (target / "release.json").exists():
            run(["git", "-C", self.source, "worktree", "remove", "--force", target / "checkout"],
                check=False, stderr=subprocess.DEVNULL)
            shutil.rmtree(target, ignore_errors=True)
            run(["git", "-C", self.source, "worktree", "prune"])
            target.mkdir(mode=0o755)
            run(["git", "-C", self.source, "worktree", "add", "--quiet", "--detach", target / "checkout", commit])
        elif (target / "release.json").read_text(encoding="utf-8") == text:
            return target
        # Also when GitHub published the same commit again with rebuilt images.
        write_atomic(target / "web-client", web + "\n", 0o644)
        write_atomic(target / "release.json", text, 0o644)
        return target

    def use(self, commit):
        """Point the game and the page at one prepared release."""
        link = self.root / "current.new"
        link.unlink(missing_ok=True)
        link.symlink_to(self.releases / commit)
        os.replace(link, self.current)
        web = (self.releases / commit / "web-client").read_text(encoding="utf-8").strip()
        write_atomic(self.root / "web.env", f"WEB_IMAGE={web}\n", 0o644)

    def update(self):
        """One try. The install tool itself puts the old version back when the new one doesn't work."""
        if self.state.get("newWorld"):
            return
        release, text, web = self.fetch_release()
        commit = release["commit"]
        if commit == self.state.get("commit") or commit == self.state.get("failed"):
            return
        if commit == self.state.get("fixable") and self.now() < self.state.get("fixableUntil", 0):
            return
        target = self.prepare(release, text, web)
        if self.playing():
            print("A newer version is ready and waits until nobody is playing")
            self.save(waiting=commit)
            return
        # A restart of the box in the middle leaves this mark, and the next tick then stops for a person.
        self.save(waiting=commit, changing="update")
        run(["systemctl", "stop", GAME_UNIT])
        code = self.tool(target / "checkout", "update", "--release", target / "release.json")
        if code == UPDATED:
            self.use(commit)
            self.save(commit=commit, updatedAt=self.stamp(), waiting=None, changing=None, fixable=None,
                      fixableUntil=None, failed=None)
            run(["systemctl", "restart", WEB_UNIT])
            print(f"Now on {commit}")
        elif code == FIXABLE:
            self.save(changing=None, fixable=commit, fixableUntil=self.now() + _RETRY_SECONDS)
            print("The update changed nothing and is tried again in an hour", file=sys.stderr)
        elif code == NEEDS_NEW_WORLD:
            # The old version stays open, with its backups. Later versions hold the same change.
            self.save(changing=None, newWorld=True)
            print("This version needs a new world, so updates wait for a person", file=sys.stderr)
        elif code == ROLLED_BACK:
            # Only this version is skipped: a later one may hold the fix.
            self.save(changing=None, waiting=None, failed=commit)
            print(f"{commit} didn't work; the old version is back", file=sys.stderr)
        else:
            self.save(blocked="needs-a-person")
            raise Stopped(f"The update ended with {code}; the game stays closed until a person has looked")
        run(["systemctl", "start", GAME_UNIT])
        self.discard_old_releases()

    def discard_old_releases(self):
        """Keep what is installed and what is waiting. Only images that a release here named are removed."""
        keep = {self.state.get("commit"), self.state.get("waiting")}
        kept, old = set(), []
        for target in self.releases.iterdir():
            if not _COMMIT.fullmatch(target.name):
                continue
            images = set()
            if (target / "release.json").exists():
                images = {*json.loads((target / "release.json").read_text(encoding="utf-8"))["images"].values(),
                          (target / "web-client").read_text(encoding="utf-8").strip()}
            if target.name in keep:
                kept |= images
            else:
                old.append((target, images))
        for target, images in old:
            for reference in images - kept:
                run(["docker", "image", "rm", reference], check=False, stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL)
            run(["git", "-C", self.source, "worktree", "remove", "--force", target / "checkout"], check=False)
            shutil.rmtree(target)

    # Certificate

    def renew_certificate(self):
        """TCP Proxy ends Telnet's TLS itself, so it needs the files. The install tool remembers them."""
        namespace, name = self.certificate.split("/")
        secret = json.loads(output(["k3s", "kubectl", "--namespace", namespace, "get", "secret", name,
                                    "--output", "json"]))["data"]
        digest = hashlib.sha256((secret["tls.crt"] + secret["tls.key"]).encode()).hexdigest()
        if digest == self.state.get("certificate") or self.playing():
            return
        self.telnet.mkdir(mode=0o700, exist_ok=True)
        os.chown(self.telnet, self.uid, self.gid)
        for item in ("tls.crt", "tls.key"):
            decoded = base64.b64decode(secret[item], validate=True).decode("ascii")
            write_atomic(self.telnet / item, decoded)
            os.chown(self.telnet / item, self.uid, self.gid)
        self.save(changing="certificate")
        run(["systemctl", "stop", GAME_UNIT])
        code = self.tool(self.current / "checkout", "public", "--origin", self.origin,
                         "--telnet-certificate", self.telnet / "tls.crt", "--telnet-key", self.telnet / "tls.key")
        if code != 0:
            self.save(blocked="needs-a-person")
            raise Stopped(f"Handing over the certificate ended with {code}")
        self.save(changing=None, certificate=digest)
        run(["systemctl", "start", GAME_UNIT])

    # Backups

    def back_up(self):
        """Take one a day and send it away encrypted. A failed upload never closes the game again."""
        taken = self.state.get("taken")
        if not taken or taken == self.state.get("backup"):
            due = max(self.state.get("takenTime", 0) + _BACKUP_SECONDS,
                      self.state.get("backupTried", 0) + _RETRY_SECONDS)
            if self.now() < due or self.playing():
                return
            taken = self.take_backup()
        self.send_backup(taken)

    def take_backup(self):
        stamp = self.stamp()
        folder = self.backups / stamp
        folder.mkdir(mode=0o700)
        os.chown(folder, self.uid, self.gid)
        self.save(changing="backup", backupTried=self.now())
        run(["systemctl", "stop", GAME_UNIT])
        try:
            code = self.tool(self.current / "checkout", "backup", "--to", folder)
        finally:
            run(["systemctl", "start", GAME_UNIT])
        if code != 0:
            shutil.rmtree(folder)
            self.save(changing=None)
            raise Stopped(f"The backup ended with {code}")
        # Which version made it: a restore needs the same one.
        shutil.copy(self.current / "release.json", folder / "playtest-release.json")
        self.save(changing=None, taken=stamp, takenTime=self.now())
        return stamp

    def send_backup(self, stamp):
        name = f"firemud-playtest-{stamp}.tar.age"
        sealed = self.backups / name
        tar = subprocess.Popen(["tar", "--create", "--zstd", "--directory", str(self.backups), stamp],
                               stdout=subprocess.PIPE)
        age = subprocess.run(["age", "--recipient", self.recipient, "--output", str(sealed)], stdin=tar.stdout, check=False)
        tar.stdout.close()
        require(tar.wait() == 0 and age.returncode == 0, "The backup could not be encrypted")
        run(["rclone", "copyto", sealed, f"{self.remote}/{name}"])
        listed = json.loads(output(["rclone", "lsjson", "--files-only", self.remote]))
        remote = {item["Name"]: item["Size"] for item in listed}
        require(remote.get(name) == sealed.stat().st_size, "The uploaded backup isn't complete")
        sealed.unlink()
        self.save(backup=stamp)
        # Old ones go only after a newer one has arrived, and only files with this exact kind of name.
        ours = re.compile(r"firemud-playtest-\d{8}T\d{6}Z\.tar\.age")
        for old in sorted(filter(ours.fullmatch, remote))[:-_KEEP_REMOTE]:
            run(["rclone", "deletefile", f"{self.remote}/{old}"])
        for old in sorted(item for item in self.backups.iterdir() if item.is_dir())[:-_KEEP_LOCAL]:
            shutil.rmtree(old)

    def stamp(self):
        return time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(self.now()))

    # Commands

    def tick(self):
        if self.state.get("changing"):
            self.save(blocked=self.state.get("blocked") or "needs-a-person")
        if self.state.get("blocked"):
            raise Stopped(f"Stopped for a person ({self.state['blocked']}); see README.md, then run `retry`")
        require(self.state.get("commit"), "The game isn't installed yet")
        failures = []
        for step in (self.back_up, self.renew_certificate, self.update):
            try:
                step()
            except (Stopped, OSError, ValueError, KeyError) as failure:
                failures.append(str(failure) if isinstance(failure, Stopped) else type(failure).__name__)
                if self.state.get("changing") or self.state.get("blocked"):
                    break
        self.publish_status()
        require(not failures, "; ".join(failures))

    def adopt(self, commit):
        """After the first installation by hand: this is the version that is installed."""
        require(_COMMIT.fullmatch(commit) and (self.releases / commit / "release.json").exists(),
                "Prepare that release first")
        self.use(commit)
        self.save(commit=commit, updatedAt=self.stamp())

    def retry(self):
        self.save(blocked=None, changing=None, newWorld=None, failed=None, backupTried=None, fixable=None, fixableUntil=None)

    def open(self):
        """The game's service. After a restart of the box or of Docker every process is new, and has to register."""
        checkout = self.current.resolve() / "checkout"
        command = [self.python, str(checkout / TOOL)]
        folder = ["--folder", str(self.folder)]
        run(["docker", "start", NODE], stdout=subprocess.DEVNULL)
        started = output(["docker", "inspect", "--format", "{{.State.StartedAt}}", NODE])
        seen = self.folder.parent / "home" / "registered-node"
        if not seen.exists() or seen.read_text(encoding="utf-8") != started:
            run([*command, "reregister", *folder], cwd=checkout)
            write_atomic(seen, started)
        os.chdir(checkout)
        os.execv(self.python, [*command, "play", *folder, "--service",
                               "--telnet-port", str(TELNET_PORT), "--gateway-port", str(GATEWAY_PORT)])


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("tick", "prepare", "retry", "open"):
        commands.add_parser(name)
    commands.add_parser("adopt").add_argument("commit")
    options = parser.parse_args(argv)
    try:
        server = Server(json.loads(CONFIG.read_text(encoding="utf-8")))
        if options.command == "open":
            server.open()
            return 0
        with open(server.root / "lock", "w", encoding="utf-8") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise Stopped("Another run is still busy") from None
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
