"""Run repository Flyway against the installed native Postgres owner databases."""

import hashlib
import json
import os
import subprocess
import tempfile
import time

from native_catalog_support import commands, postgres_pod, read_json, require, run, save_receipt

# Keep setup, lock wait, work and cancellation inside the existing outer cap.
GRADLE_LOCK_SECONDS = 30
GRADLE_RUN_SECONDS = 230
GRADLE_CANCEL_SECONDS = 30
GRADLE_TOTAL_SECONDS = 300
TUNNEL_START_SECONDS = 15

GAME_LOGIC_SCHEMA = "game_logic_service"
GAME_LOGIC_MIGRATION = "1003"
GAME_LOGIC_MIGRATION_RECEIPT = "game-logic-migration-receipt.json"


_FIRST_OPEN_OWNER_TARGETS = {
    "game-session-service": ("game_session_service", "1074.1"),
    "world-management-service": ("world_management_service", "1070.10"),
}


def first_open_migration_bindings(raw: bytes, postgres_pod_uid: str) -> list[dict[str, str]]:
    receipt = json.loads(raw)
    expected = {name: version for name, (_, version) in _FIRST_OPEN_OWNER_TARGETS.items()}
    if (
        not isinstance(receipt, dict)
        or receipt.get("fresh") is not True
        or not postgres_pod_uid
        or receipt.get("postgresPodUid") != postgres_pod_uid
        or receipt.get("ownerMigrations") != expected
    ):
        raise ValueError("First-OPEN owner migrations differ from the installed PostgreSQL receipt")
    versions = receipt["ownerMigrations"]
    digest = "sha256:" + hashlib.sha256(raw).hexdigest()
    return [
        {"name": name, "version": versions[name], "digest": digest}
        for name in ("world-management-service", "game-session-service")
    ]


def read_owner_migration_version(kube, service, schema, version):
    query = (
        f"SELECT version FROM {schema}.flyway_schema_history_{schema} "
        "WHERE success ORDER BY installed_rank DESC LIMIT 1;"
    )
    live_version = run(
        kube
        + [
            "exec",
            "postgres",
            "--",
            "psql",
            "-XqAt",
            "-U",
            "postgres",
            "-d",
            schema,
            "-v",
            "ON_ERROR_STOP=1",
            "-c",
            query,
        ]
    ).strip()
    require(live_version == version, f"{service} owner migration version differs: {live_version}")
    return live_version


def migrate_owners(repo, root, targets, receipt_name):
    _, kube, _ = commands(root)
    backing = read_json(root / "postgres-installation-receipt.json")
    postgres_pod(kube, backing)
    credentials = read_json(root / "database-credentials.json")["owners"]
    tunnel_command = kube + ["port-forward", "--address", "127.0.0.1", "pod/postgres", ":5432"]
    saga = repo / "services/common-saga/src/main/resources/db/migration/saga"
    # The Gradle supervisor verifies the existing local resource-session lease.
    session_fd = os.environ.get("FIREMUD_LOCAL_RESOURCE_SESSION_FD")
    session_fds = (int(session_fd),) if session_fd is not None else ()
    results = {}
    # Keep tunnel startup inside the installed Kind fifteen-second start budget,
    # including process creation and every poll.
    tunnel_deadline = time.monotonic() + TUNNEL_START_SECONDS
    with tempfile.TemporaryFile() as output, subprocess.Popen(tunnel_command, stdout=output, stderr=output) as tunnel:
        try:
            port = bound_port(tunnel, output.fileno(), tunnel_deadline)
            remaining = tunnel_deadline - time.monotonic()
            require(remaining > 0, "Fresh owner database TCP tunnel did not bind")
            postgres_pod(kube, backing, timeout=remaining)
            require(tunnel.poll() is None, "Fresh owner database TCP tunnel exited before binding")
            require(time.monotonic() < tunnel_deadline, "Fresh owner database TCP tunnel did not bind")
            for service, (schema, version) in targets.items():
                postgres_pod(kube, backing)
                if service == "game-session-service" and "gameSessionMigration" in backing:
                    from kind_smoke_legacy_migration import verify_runtime_migration

                    # Verified storage is already migrated before the runtime receives its TCP endpoint.
                    # Running Gradle Flyway again would discard the distinction between the two phases.
                    verify_runtime_migration(kube, backing["gameSessionMigration"], backing)
                    live_version = read_owner_migration_version(kube, service, schema, version)
                    postgres_pod(kube, backing)
                    results[service] = live_version
                    continue
                locations = (repo / "services" / service / "src/main/resources/db/migration", saga)
                env = dict(
                    os.environ,
                    FLYWAY_URL=f"jdbc:postgresql://127.0.0.1:{port}/{schema}",
                    FLYWAY_USER=schema,
                    FLYWAY_PASSWORD=credentials[schema],
                    FIREMUD_LOCK_GRADLE_WAIT="1",
                    FIREMUD_LOCK_GRADLE_WAIT_SECONDS=str(GRADLE_LOCK_SECONDS),
                    FIREMUD_LOCK_GRADLE_RUN_SECONDS=str(GRADLE_RUN_SECONDS),
                    FIREMUD_LOCK_GRADLE_CANCEL_SECONDS=str(GRADLE_CANCEL_SECONDS),
                )
                exercise = [
                    "bash",
                    "dev-tools/validation/run-locked-gradle.sh",
                    "--no-configuration-cache",
                    f"-Dflyway.schemas={schema}",
                    f"-Dflyway.defaultSchema={schema}",
                    f"-Dflyway.table=flyway_schema_history_{schema}",
                    "-Dflyway.postgresql.transactional.lock=false",
                    f"-Dflyway.placeholders.serviceSchema={schema}",
                    "-Dflyway.locations=" + ",".join(f"filesystem:{path}" for path in locations),
                    f":{service}:flywayMigrate",
                ]
                result = subprocess.run(
                    exercise,
                    cwd=repo,
                    env=env,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=GRADLE_TOTAL_SECONDS,
                    check=False,
                    pass_fds=session_fds,
                )
                require(result.returncode == 0, f"{service} owner migration failed ({result.returncode})")
                live_version = read_owner_migration_version(kube, service, schema, version)
                postgres_pod(kube, backing)
                results[service] = live_version
        finally:
            if tunnel.poll() is None:
                tunnel.terminate()
                try:
                    tunnel.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    tunnel.kill()
                    tunnel.wait()
    return save_receipt(
        root,
        receipt_name,
        {
            "ownerMigrations": results,
            "postgresPodUid": backing["podUid"],
            "fresh": True,
        },
    )


def bound_port(tunnel, output, deadline):
    while time.monotonic() < deadline:
        require(tunnel.poll() is None, "Fresh owner database TCP tunnel exited before binding")
        for line in os.pread(output, 8192, 0).decode().splitlines():
            if line.startswith("Forwarding from 127.0.0.1:"):
                port = int(line.split(":", 2)[-1].split()[0])
                # Retained output from an exited tunnel or a late read is not admission.
                require(tunnel.poll() is None, "Fresh owner database TCP tunnel exited before binding")
                require(time.monotonic() < deadline, "Fresh owner database TCP tunnel did not bind")
                return port
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        time.sleep(min(0.1, remaining))
    raise RuntimeError("Fresh owner database TCP tunnel did not bind")


def migrate_first_open_owners(repo, root):
    return migrate_owners(
        repo,
        root,
        _FIRST_OPEN_OWNER_TARGETS,
        "fresh-owner-migration-receipt.json",
    )


def migrate_observer_owners(repo, root):
    return migrate_owners(
        repo,
        root,
        {
            "automation-scripting-service": ("automation_scripting_service", "1007"),
            "social-groups-service": ("social_groups_service", "1007"),
            "entity-management-service": ("entity_management_service", "1027"),
        },
        "observer-migrations-receipt.json",
    )


def migrate_game_logic_owner(repo, root):
    return migrate_owners(
        repo,
        root,
        {"game-logic-service": (GAME_LOGIC_SCHEMA, GAME_LOGIC_MIGRATION)},
        GAME_LOGIC_MIGRATION_RECEIPT,
    )
