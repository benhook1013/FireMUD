"""Compact status and bring-up for the existing devUp local Compose profile."""

import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FILES = tuple(ROOT / "docker" / name for name in (
    "docker-compose.yml",
    "docker-compose.override.yml",
    "docker-compose.local-images.override.yml",
    "docker-compose.local-mtls.override.yml",
))
# Select only the status fields and Compose identity labels; never request a
# container's environment, complete label set, command line, or logs.
FIELDS = ('{{json .Service}},{{json .State}},{{json .Health}},{{json .ExitCode}},'
          '{{json .ID}},{{json .Project}},'
          '{{json (.Label "com.docker.compose.project.working_dir")}},'
          '{{json (.Label "com.docker.compose.project.config_files")}},'
          '{{json (.Label "com.docker.compose.oneoff")}}')
PS_FORMAT = "[" + FIELDS + "]"
SERVICE = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*")
PROJECT = re.compile(r"[a-z0-9][a-z0-9_-]*")
CONTAINER = re.compile(r"[0-9a-f]{12,64}")
# minio-setup is not a selected service or dependency of Gradle devUp.
OUTSIDE_DEV_UP = {"minio-setup"}
READ_TIMEOUT = 10
START_TIMEOUT = 1200
READY_TIMEOUT = 180


class StatusError(Exception):
    """A local status failure that is safe to print without raw subprocess output."""


def profile():
    environment = os.environ.copy()
    project = environment.get("COMPOSE_PROJECT_NAME") or "docker"
    if not PROJECT.fullmatch(project):
        raise StatusError("invalid local Compose project name")
    environment["COMPOSE_PROJECT_NAME"] = project
    if not environment.get("FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT", "").strip():
        data_home = environment.get("XDG_DATA_HOME") or str(Path.home() / ".local/share")
        environment["FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT"] = str(Path(data_home) / "firemud/local-compose-mtls")
    args = ["docker", "compose", "--project-name", project]
    for file in FILES:
        args.extend(("-f", str(file)))
    return project, environment, args


def query(args, env, timeout=READ_TIMEOUT):
    try:
        result = subprocess.run(args, check=False, cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                timeout=timeout, text=True, encoding="utf-8", errors="strict")
    except (OSError, UnicodeError, subprocess.TimeoutExpired) as exc:
        raise StatusError("local Compose query failed or timed out") from exc
    if result.returncode:
        raise StatusError("local Compose query failed; check your local Docker/Compose setup")
    return result.stdout


def local_docker_environment(env):
    endpoint = env.get("DOCKER_HOST") if not env.get("DOCKER_CONTEXT") else None
    if not endpoint:
        endpoint = query(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], env).strip()
    if not endpoint.startswith(("unix:///", "npipe:////./pipe/")):
        raise StatusError("select a local Docker socket before using FireMUD local commands")
    # A context name (including the ambient default) is mutable. Pin the
    # resolved endpoint for Compose and the devUp child, not the name.
    pinned = env.copy()
    pinned.pop("DOCKER_CONTEXT", None)
    pinned["DOCKER_HOST"] = endpoint
    return pinned


def services(args, env):
    # A new checkout may not yet have the .env that the Gradle task prepares.
    names = query([*args, "config", "--no-env-resolution", "--services"], env).splitlines()
    if not names or len(set(names)) != len(names) or not all(SERVICE.fullmatch(n) for n in names):
        raise StatusError("invalid local Compose service roster")
    return sorted(set(names) - OUTSIDE_DEV_UP)


def snapshot(env, project, names, timeout=READ_TIMEOUT):
    # Query by explicit name without reloading env_file or reading logs.
    raw = query(["docker", "compose", "--project-name", project, "ps", "--all", "--format", PS_FORMAT], env, timeout)
    observed = {name: [] for name in names}
    for line in raw.splitlines():
        try:
            name, state, health, code, reference, owner, directory, files, oneoff = json.loads(line)
            if (not all(isinstance(v, str) for v in (name, state, health, reference, owner, directory, files, oneoff))
                    or type(code) is not int or not CONTAINER.fullmatch(reference)):
                raise ValueError
        except (TypeError, ValueError) as exc:
            raise StatusError("invalid local Compose status response") from exc
        if (owner != project or directory != str(FILES[0].parent)
                or files != ",".join(map(str, FILES))):
            raise StatusError("project contains containers from another checkout or Compose profile; select a different COMPOSE_PROJECT_NAME")
        if name in observed and oneoff.lower() != "true":
            observed[name].append((state, health, code, reference))
    return [service_status(name, observed[name]) for name in names]


def service_status(name, containers):
    """Return a single conservative row for a service, including scaled replicas."""
    if not containers:
        return name, "failed", "no container", None, False
    rows = []
    for state, health, code, reference in containers:
        if state == "running" and health == "healthy":
            rows.append((0, "healthy", "health check passed", None, False))
        elif state == "running" and not health:
            rows.append((0, "up", "running without a health check", None, False))
        elif state == "running" and health == "starting":
            rows.append((1, "failed", "startup still pending", reference, True))
        else:
            reason = {
                "exited": f"container exited ({code})", "dead": "container died",
                "created": "container has not started", "paused": "container is paused",
                "restarting": "container is restarting",
            }.get(state, "health check failed" if health == "unhealthy" else "not ready")
            rows.append((2, "failed", reason, reference, False))
    _, level, reason, reference, pending = max(rows, key=lambda row: row[0])
    return name, level, reason, reference, pending


def render(rows):
    for name, state, reason, reference, _ in rows:
        hint = f"; see: docker logs --tail 80 {reference}" if state == "failed" and reference else ""
        print(f"{name}: {state} ({reason}{hint})")


def ready(rows):
    return all(state != "failed" for _, state, _, _, _ in rows)


def run(mode):
    project, env, args = profile()
    env = local_docker_environment(env)
    names = services(args, env)
    rows = snapshot(env, project, names)
    start_failed = False
    checked_start = False
    if mode == "up" and not ready(rows):
        if all(state != "failed" or pending for _, state, _, _, pending in rows):
            deadline = time.monotonic() + READY_TIMEOUT
            while not ready(rows) and all(
                state != "failed" or pending for _, state, _, _, pending in rows
            ):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                time.sleep(min(2, remaining))
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                rows = snapshot(env, project, names, min(READ_TIMEOUT, remaining))
        else:
            # devUp owns preparation, image builds and the canonical Compose wait.
            try:
                result = subprocess.run(["./gradlew", "devUp"], check=False, cwd=ROOT, env=env,
                                        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL, timeout=START_TIMEOUT)
                start_failed = result.returncode != 0
                checked_start = not start_failed
            except (OSError, subprocess.TimeoutExpired):
                start_failed = True
            if start_failed:
                print(
                    "Local devUp failed or timed out. Confirm the original attempt has ended and "
                    "verify the same local Docker endpoint, Compose project and checkout before any retry.",
                    file=sys.stderr,
                )
            rows = snapshot(env, project, names)
    render(rows)
    if mode == "up" and ready(rows) and not checked_start and not start_failed:
        # Matching Compose labels and liveness do not prove the actual mounts
        # or retained local mTLS material. Stay read-only rather than blindly
        # mutating an already-running stack to try to establish that proof.
        print(
            "The existing stack is running, but its local mTLS profile was not verified. "
            "Status is observational only; verify the effective certificate mounts and retained material.",
            file=sys.stderr,
        )
        return 1
    return 0 if ready(rows) and not start_failed else 1


def main():
    if len(sys.argv) != 2 or sys.argv[1] not in {"up", "status"}:
        print("Usage: firemud-cli.sh {up|status}", file=sys.stderr)
        return 2
    try:
        return run(sys.argv[1])
    except StatusError as exc:
        print(exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
