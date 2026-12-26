"""Install and verify Game Session storage boundaries for the disposable first OPEN."""

import json
import secrets
from base64 import b64encode

from kind_receiver_deployments import _STAGED_READINESS_PREFIX, _has_authored_readiness_probe

FIRST_OPEN_DATABASE_ROLE = "game_session_first_open"
_LOBBY_JOIN = "game_session_direct_text_authenticated_lobby_join"
_LOBBY_JOIN_COLUMNS = {
    "INSERT": ("scope_record_id", "join_request_id", "request_bytes", "state"),
    "UPDATE": ("state", "reply_bytes"),
}
POSITIVE_JOIN_ROLE_GRANTS = "\n".join(
    f"GRANT {mode} ({', '.join(columns)}) ON game_session_service.{_LOBBY_JOIN}"
    f" TO {FIRST_OPEN_DATABASE_ROLE};"
    for mode, columns in _LOBBY_JOIN_COLUMNS.items()
)


def _positive_join_column_readback():
    return "\n".join(
        f"""AND ARRAY(
            SELECT a.attname::text FROM pg_attribute a
            WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
                AND has_column_privilege('{FIRST_OPEN_DATABASE_ROLE}', c.oid, a.attnum, '{mode}')
            ORDER BY a.attname COLLATE "C"
        ) = ARRAY[{", ".join("'" + name + "'" for name in sorted(columns))}]"""
        for mode, columns in _LOBBY_JOIN_COLUMNS.items()
    )


POSITIVE_JOIN_ROLE_READBACK = f"""EXISTS (
    SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'game_session_service' AND c.relname = '{_LOBBY_JOIN}' AND c.relkind = 'r'
        AND has_table_privilege('{FIRST_OPEN_DATABASE_ROLE}', c.oid, 'SELECT')
        AND NOT has_table_privilege('{FIRST_OPEN_DATABASE_ROLE}', c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER')
        AND NOT has_any_column_privilege('{FIRST_OPEN_DATABASE_ROLE}', c.oid,
            'INSERT WITH GRANT OPTION,UPDATE WITH GRANT OPTION,SELECT WITH GRANT OPTION,REFERENCES')
        {_positive_join_column_readback()}
)"""
FIRST_OPEN_LIFECYCLE_ROLE = "game_session_fixture_lifecycle"
FIRST_OPEN_LIFECYCLE_PASSWORD = "game-session/first-open-lifecycle.password"
_FIXTURE_SCHEMA = "game_session_first_open_fixture"
_LOCK_ROUTINE = f"{_FIXTURE_SCHEMA}.lock_run_owned_first_open_admission_representations()"
_CREDENTIAL = "game-session-first-open-database"
_PASSWORD_ENV = "FIREMUD_POSTGRES_PASSWORD"

# The finite migration deliberately keeps the actual schema owner NOLOGIN.
# The installer authenticates separately from the deployed Game Session runtime.
_LIFECYCLE_READ_COLUMNS = {
    "game_session_run_owned_fixture_runtime_completion": (
        "canonical_game_instance_id", "canonical_tenant_id", "realm_id", "playable_state_namespace_id",
        "canonical_version_id", "game_session_tenant_id", "game_instance_id", "active_lifecycle_epoch",
        "fixture_provenance_digest", "target_namespace", "initial_admission_request_id", "request_digest",
        "hold_id", "hold_fence", "hold_binding_digest", "completed_running_row_version",
        "control_plane_request_id", "origin_kind", "playable_state_scope",
    ),
    "game_session_canonical_initial_admission_attempt": (
        "target_namespace", "initial_admission_request_id", "pointer_id", "pointer_version", "audit_event_id",
        "status", "commit_proof_digest",
    ),
    "gameplay_admission_pointer": (
        "id", "pointer_version", "target_namespace", "realm_id", "canonical_game_instance_id",
        "initial_admission_request_id", "initial_admission_request_digest", "initial_admission_active_epoch",
        "initial_admission_hold_id", "initial_admission_hold_fence", "initial_admission_hold_binding_digest",
        "admission_state",
    ),
    "gameplay_admission_pointer_event": (
        "id", "pointer_version", "target_namespace", "realm_id", "canonical_game_instance_id", "admission_state",
    ),
    "game_instances": ("id", "tenant_id", "row_version", "status"),
}
_DRAIN_SIGNATURE = "varchar,uuid,uuid,uuid,bigint,bigint,bigint,varchar"
_CLEANUP_SIGNATURE = "varchar,uuid,bytea"
_LIFECYCLE_ROUTINES = (
    f"gs_begin_run_owned_fixture_draining({_DRAIN_SIGNATURE})",
    f"gs_read_run_owned_fixture_draining({_DRAIN_SIGNATURE})",
    f"gs_ack_run_owned_first_open_cleanup({_CLEANUP_SIGNATURE})",
    f"gs_read_run_owned_first_open_cleanup_ack({_CLEANUP_SIGNATURE})",
)
_FIRST_OPEN_ENVIRONMENT = {
    "FIREMUD_POSTGRES_DATABASE": "game_session_service",
    "FIREMUD_POSTGRES_USER": FIRST_OPEN_DATABASE_ROLE,
    "FIREMUD_POSTGRES_USERNAME": FIRST_OPEN_DATABASE_ROLE,
    "SERVICE_SCHEMA": "game_session_service",
    "SPRING_FLYWAY_ENABLED": "false",
    "FIREMUD_RECONNECTION_BUFFER_EXPIRYSWEEP_ENABLED": "false",
    # Closed ports: PLAY uses its own connection. URLs, because the image's start script waits for
    # the servers that the HOST settings name.
    "FIREMUD_REDIS_COORD_URL": "redis://127.0.0.1:1",
    "FIREMUD_REDIS_CACHE_URL": "redis://127.0.0.1:2",
    "MANAGEMENT_ENDPOINT_HEALTH_GROUP_FIRSTOPEN_INCLUDE": "readinessState,db",
}

_ADMISSION_LOCK_BODY = """
BEGIN
    LOCK TABLE game_session_service.gameplay_admission_pointer,
        game_session_service.gameplay_admission_pointer_event,
        game_session_service.game_session_canonical_closed_admission_pointer_request,
        game_session_service.gameplay_initial_admission_bind_catalog,
        game_session_service.gameplay_initial_admission_bind_attempt
    IN SHARE ROW EXCLUSIVE MODE;
END;
"""
FIRST_OPEN_ADMISSION_LOCK_INSTALL = f"""
CREATE FUNCTION {_LOCK_ROUTINE}
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $lock${_ADMISSION_LOCK_BODY}$lock$;
REVOKE ALL ON FUNCTION {_LOCK_ROUTINE} FROM PUBLIC;
GRANT EXECUTE ON FUNCTION {_LOCK_ROUTINE}
TO game_session_first_open;
"""

_FIRST_OPEN_WRITABLE_TABLES = (
    'game_instances',
    'game_session_authored_world_source_intake',
    'game_session_authored_world_tenant_source_binding',
    'game_session_canonical_initial_admission_attempt',
    'game_session_canonical_initial_admission_intent',
    'game_session_canonical_instance_launch',
    'game_session_canonical_realm_catalog',
    'game_session_fresh_tenant_association',
    'game_session_run_owned_fixture_runtime_completion',
    'game_session_runtime_family_catalog_snapshot',
    'game_session_tenant_canonical_claim',
    'game_session_tenant_scope_reservation',
    'gameplay_admission_pointer',
    'gameplay_admission_pointer_event',
    'gameplay_tenant_shared_playable_state_namespace',
)
_FIRST_OPEN_GRANT_TABLES = ",\n".join(
    f"    game_session_service.{name}" for name in _FIRST_OPEN_WRITABLE_TABLES
)
_FIRST_OPEN_WRITABLE_VALUES = ", ".join(f"('{name}')" for name in _FIRST_OPEN_WRITABLE_TABLES)

_FIRST_OPEN_WRITABLE_SEQUENCES = (
    'game_instances_id_seq',
    'game_session_tenant_scope_reservatio_game_session_tenant_id_seq',
    'gameplay_admission_pointer_id_seq',
    'gameplay_admission_pointer_event_id_seq',
)
_FIRST_OPEN_GRANT_SEQUENCES = ",\n".join(
    f"    game_session_service.{name}" for name in _FIRST_OPEN_WRITABLE_SEQUENCES
)
_FIRST_OPEN_SEQUENCE_VALUES = ", ".join(f"('{name}')" for name in _FIRST_OPEN_WRITABLE_SEQUENCES)

FIRST_OPEN_ROLE_BOOTSTRAP = rf"""
BEGIN;
DO $fixture$
BEGIN
    IF current_database() <> 'game_session_service'
        OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname = 'game_session_service') THEN
        RAISE EXCEPTION 'First OPEN role requires the migrated disposable Game Session database';
    END IF;
END
$fixture$;
CREATE ROLE game_session_first_open LOGIN PASSWORD :'password';
GRANT CONNECT ON DATABASE game_session_service TO game_session_first_open;
GRANT USAGE ON SCHEMA game_session_service TO game_session_first_open;
GRANT SELECT ON ALL TABLES IN SCHEMA game_session_service TO game_session_first_open;
GRANT INSERT, UPDATE ON
{_FIRST_OPEN_GRANT_TABLES}
TO game_session_first_open;
GRANT USAGE ON SEQUENCE
{_FIRST_OPEN_GRANT_SEQUENCES}
TO game_session_first_open;
-- The fixture lock is outside the migrated service schema's sealed runtime catalog.
SELECT format('CREATE SCHEMA {_FIXTURE_SCHEMA} AUTHORIZATION %I', pg_get_userbyid(relowner))
FROM pg_class WHERE oid = 'game_session_service.gameplay_admission_pointer'::regclass
\gexec
REVOKE ALL ON SCHEMA {_FIXTURE_SCHEMA} FROM PUBLIC;
GRANT USAGE ON SCHEMA {_FIXTURE_SCHEMA} TO game_session_first_open;
SELECT format('SET LOCAL ROLE %I', pg_get_userbyid(relowner))
FROM pg_class WHERE oid = 'game_session_service.gameplay_admission_pointer'::regclass
\gexec
{FIRST_OPEN_ADMISSION_LOCK_INSTALL}
COMMIT;
"""

def _role_readback(*, held_login=False, positive_join=False):
    writable_values = _FIRST_OPEN_WRITABLE_VALUES
    unexpected_write = """                OR (
                    NOT EXISTS (SELECT FROM writable w WHERE w.name = c.relname)
                    AND (
                        has_table_privilege(c.oid, 'INSERT,UPDATE')
                        OR has_any_column_privilege(c.oid, 'INSERT,UPDATE')
                    )
                )"""
    missing_write = """            OR NOT has_table_privilege(c.oid, 'INSERT')
            OR NOT has_table_privilege(c.oid, 'UPDATE')"""
    if held_login:
        join_exception = f"AND c.relname <> '{_LOBBY_JOIN}'" if positive_join else ""
        writable_values = ", ".join(
            f"('{name}', {operation})"
            for name, operation in (
                *((name, "TRUE") for name in _FIRST_OPEN_WRITABLE_TABLES),
                ("game_session_initial_gameplay_login_journal", "TRUE"),
                ("game_session_direct_text_authenticated_lobby_current", "TRUE"),
                ("game_session_direct_text_authenticated_lobby_scope", "FALSE"),
            )
        )
        unexpected_write = f"""                OR (
                    NOT EXISTS (SELECT FROM writable w WHERE w.name = c.relname)
                    {join_exception}
                    AND (
                        has_table_privilege(c.oid, 'INSERT')
                        OR has_any_column_privilege(c.oid, 'INSERT')
                    )
                )
                OR (
                    NOT EXISTS (SELECT FROM writable w WHERE w.name = c.relname AND w.can_update)
                    {join_exception}
                    AND (
                        has_table_privilege(c.oid, 'UPDATE')
                        OR has_any_column_privilege(c.oid, 'UPDATE')
                    )
                )"""
        missing_write = """            OR NOT has_table_privilege(c.oid, 'INSERT')
            OR (w.can_update AND NOT has_table_privilege(c.oid, 'UPDATE'))"""
    writable_columns = "name, can_update" if held_login else "name"
    exact_join_readback = f"\n    AND {POSITIVE_JOIN_ROLE_READBACK}" if positive_join else ""
    return f"""
WITH excluded(name) AS (VALUES
    ('gameplay_command'), ('player_command_history'), ('player_command_history_retention_sweep_state'),
    ('remote_command_coordinator'), ('remote_followup'), ('remote_followup_result'), ('resume_transcript_entry'),
    ('tick_batch'), ('tick_effect')
), writable({writable_columns}) AS (VALUES {writable_values}),
allowed_sequence(name) AS (VALUES {_FIRST_OPEN_SEQUENCE_VALUES}),
game_session_sequences AS MATERIALIZED (
    SELECT c.oid, c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'game_session_service' AND c.relkind = 'S'
)
SELECT current_user = :'role' AND session_user = current_user
    AND EXISTS (
        SELECT FROM pg_proc p JOIN pg_language l ON l.oid = p.prolang
        WHERE p.oid = to_regprocedure('{_LOCK_ROUTINE}')
            AND p.prosecdef AND p.prokind = 'f' AND p.prorettype = 'void'::regtype
            AND p.proowner = (SELECT relowner FROM pg_class
                WHERE oid = 'game_session_service.gameplay_admission_pointer'::regclass)
            AND p.proconfig = ARRAY['search_path=pg_catalog'] AND l.lanname = 'plpgsql'
            AND p.prosrc = :'lock_body' AND has_function_privilege(p.oid, 'EXECUTE')
            AND NOT EXISTS (
                SELECT FROM aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) acl
                WHERE acl.grantee = 0 AND acl.privilege_type = 'EXECUTE'
            )
    )
    AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid)
    AND NOT has_database_privilege(current_database(), 'CREATE')
    AND NOT has_schema_privilege('game_session_service', 'CREATE')
    AND has_schema_privilege('{_FIXTURE_SCHEMA}', 'USAGE')
    AND NOT has_schema_privilege('{_FIXTURE_SCHEMA}', 'CREATE')
    AND EXISTS (
        SELECT FROM pg_namespace n
        WHERE n.nspname = '{_FIXTURE_SCHEMA}'
            AND n.nspowner = (SELECT relowner FROM pg_class
                WHERE oid = 'game_session_service.gameplay_admission_pointer'::regclass)
            AND NOT EXISTS (
                SELECT FROM aclexplode(coalesce(n.nspacl, acldefault('n', n.nspowner))) acl
                WHERE acl.grantee = 0
            )
    )
    AND NOT EXISTS (
        SELECT FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname IN ('game_session_service', '{_FIXTURE_SCHEMA}') AND p.prosecdef
            AND p.oid IS DISTINCT FROM to_regprocedure('{_LOCK_ROUTINE}')
            AND has_function_privilege(p.oid, 'EXECUTE')
    )
    AND NOT EXISTS (
        SELECT FROM excluded e
        LEFT JOIN pg_namespace n ON n.nspname = 'game_session_service'
        LEFT JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = e.name
        WHERE c.oid IS NULL OR c.relkind <> 'r'
            OR c.relowner = r.oid
            OR has_table_privilege(c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER')
            OR has_any_column_privilege(c.oid, 'INSERT,UPDATE')
    )
    AND NOT EXISTS (
        SELECT FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'game_session_service' AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            AND (
                c.relowner = r.oid
                OR has_table_privilege(c.oid, 'DELETE,TRUNCATE,TRIGGER')
{unexpected_write}
            )
    )
    AND NOT EXISTS (
        SELECT FROM writable w
        LEFT JOIN pg_namespace n ON n.nspname = 'game_session_service'
        LEFT JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = w.name
        WHERE c.oid IS NULL
{missing_write}
    ){exact_join_readback}
    AND NOT EXISTS (
        SELECT FROM allowed_sequence a
        WHERE NOT EXISTS (
            SELECT FROM game_session_sequences s
            WHERE s.relname = a.name AND has_sequence_privilege(s.oid, 'USAGE')
        )
    )
    AND NOT EXISTS (
        SELECT FROM game_session_sequences s
        WHERE has_sequence_privilege(s.oid, 'UPDATE')
            OR (has_sequence_privilege(s.oid, 'USAGE')
                AND NOT EXISTS (SELECT FROM allowed_sequence a WHERE a.name = s.relname))
    )
FROM pg_roles r WHERE r.rolname = current_user;
"""


_ROLE_READBACK = _role_readback()
_HELD_LOGIN_ROLE_READBACK = _role_readback(held_login=True)
_POSITIVE_JOIN_ROLE_READBACK = _role_readback(held_login=True, positive_join=True)


def require_first_open_game_session_storage(read_sql, *, held_login=False, positive_join=False):
    """Use the installed workload's own authenticated connection, under the owner's hold."""
    if positive_join and not held_login:
        raise ValueError("Positive JOIN storage requires the installed LOGIN storage boundary")
    readback = _ROLE_READBACK
    if held_login:
        readback = _POSITIVE_JOIN_ROLE_READBACK if positive_join else _HELD_LOGIN_ROLE_READBACK
    result = read_sql(
        "game-session-service",
        readback,
        {"role": FIRST_OPEN_DATABASE_ROLE, "lock_body": _ADMISSION_LOCK_BODY},
    )
    if result != "t":
        raise ValueError("Installed Game Session can write outside the first-OPEN SQL boundary")


def provision_first_open_lifecycle_role(scope):
    """Authorize only named receipt reads and termination routines in the run-owned database."""
    from kind_first_open_lifecycle import _GAME_SESSION_FIRST_OPEN_QUERY, _GAME_SESSION_LAUNCH
    from kind_native_backing import require, run, write_private

    scope.check_scope()
    receipt = json.loads((scope.artifacts / "postgres-installation-receipt.json").read_bytes())
    require(
        receipt["nodeUid"] == scope.node_uid and receipt["namespaceUid"] == scope.namespace_uid
        and receipt["gameSessionMigration"]["legacyDisposition"] == "VERIFIED",
        "First OPEN lifecycle needs the installed migration and PostgreSQL scope",
    )
    scope.check_pod("postgres", receipt["podUid"], receipt["image"])
    database = "game_session_service"
    role = FIRST_OPEN_LIFECYCLE_ROLE
    password = secrets.token_hex(32)
    base = scope.kube + ["exec", "-i", "postgres", "--"]
    options = ["-XqAt", "-v", "ON_ERROR_STOP=1", "-d", database]
    admin = base + ["psql", "-U", "postgres", *options]
    routines = ", ".join(f"{database}.{routine}" for routine in _LIFECYCLE_ROUTINES)
    read_grants = "\n".join(
        f"GRANT SELECT ({', '.join(columns)}) ON {database}.{relation} TO {role};"
        for relation, columns in _LIFECYCLE_READ_COLUMNS.items()
    )
    run(admin, f"""\\set password {password}
BEGIN;
CREATE ROLE {role} LOGIN NOINHERIT PASSWORD :'password';
GRANT CONNECT ON DATABASE {database} TO {role};
GRANT USAGE ON SCHEMA {database} TO {role};
{read_grants}
GRANT EXECUTE ON FUNCTION {routines} TO {role};
COMMIT;
""")
    authenticated = base + [
        "sh", "-ceu", 'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"',
        "psql", "-h", "127.0.0.1", "-U", role, *options,
    ]
    allowed_routines = ", ".join(f"'{database}.{routine}'::regprocedure" for routine in _LIFECYCLE_ROUTINES)
    boundary = f"""
SELECT current_user = '{role}' AND session_user = current_user
    AND NOT (rolsuper OR rolinherit OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = pg_roles.oid)
    AND NOT has_schema_privilege('{database}', 'CREATE')
    AND NOT EXISTS (
        SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = '{database}' AND c.relkind IN ('r','p','v','f','m')
          AND (has_table_privilege(c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER')
            OR has_any_column_privilege(c.oid, 'INSERT,UPDATE'))
    )
    AND (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = '{database}' AND p.prosecdef AND has_function_privilege(p.oid, 'EXECUTE')
          AND p.oid IN ({allowed_routines})) = {len(_LIFECYCLE_ROUTINES)}
    AND NOT EXISTS (
        SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = '{database}' AND p.prosecdef AND has_function_privilege(p.oid, 'EXECUTE')
          AND p.oid NOT IN ({allowed_routines})
    )
FROM pg_roles WHERE rolname = current_user;
"""
    result = run(authenticated, f"""{password}
BEGIN READ ONLY;
{boundary}
\\set operation 00000000-0000-0000-0000-000000000000
\\set tenant 00000000-0000-0000-0000-000000000000
\\set realm 00000000-0000-0000-0000-000000000000
\\set instance 00000000-0000-0000-0000-000000000000
\\set playable_namespace 00000000-0000-0000-0000-000000000000
\\set scope SHARED
\\set epoch 1
{_GAME_SESSION_FIRST_OPEN_QUERY}
{_GAME_SESSION_LAUNCH}
COMMIT;
""").strip()
    require(result == "t", "Game Session lifecycle role has unexpected capabilities or receipt state")
    scope.check_pod("postgres", receipt["podUid"], receipt["image"])
    scope.check_scope()
    write_private(scope.artifacts / FIRST_OPEN_LIFECYCLE_PASSWORD, password + "\n")


def first_open_storage_environment():
    """Expose the exact non-secret literals the installer must independently pin."""
    return dict(_FIRST_OPEN_ENVIRONMENT)


def first_open_database_reference():
    return {
        "name": _PASSWORD_ENV, "valueFrom": {"secretKeyRef": {"name": _CREDENTIAL, "key": "password"}},
    }


FIRST_OPEN_READINESS_COMMAND = (
    *_STAGED_READINESS_PREFIX,
    "/bin/sh", "-ec", "curl -fsS http://localhost:8080/actuator/health/firstopen >/dev/null",
)


def stage_first_open_game_session_storage(deployment, password):
    """Use the dedicated runtime role after the migration owner installs the schema."""
    if type(password) is not bytes or not 16 <= len(password) <= 256 or b"\0" in password:
        raise ValueError("First OPEN requires a separate Game Session runtime credential")
    namespace = deployment["metadata"]["namespace"]
    container, = deployment["spec"]["template"]["spec"]["containers"]
    env = {entry["name"]: entry.get("value") for entry in container["env"]}
    if namespace != "dev" or _PASSWORD_ENV in env or any(
        env.get(name) != value for name, value in _FIRST_OPEN_ENVIRONMENT.items()
    ):
        raise ValueError("First OPEN requires the exact pinned Game Session storage environment")
    prefix_length = len(_STAGED_READINESS_PREFIX)
    if not _has_authored_readiness_probe(container):
        raise ValueError("First OPEN requires the staged Game Session exec readiness guard")
    command = container["readinessProbe"]["exec"]["command"]
    if tuple(command[:prefix_length]) != _STAGED_READINESS_PREFIX or len(command) <= prefix_length:
        raise ValueError("First OPEN requires the staged Game Session exec readiness guard")
    command[:] = FIRST_OPEN_READINESS_COMMAND
    container["env"].append(first_open_database_reference())
    return {
        "apiVersion": "v1", "kind": "Secret", "metadata": {"name": _CREDENTIAL, "namespace": namespace},
        "immutable": True, "data": {"password": b64encode(password).decode("ascii")},
    }
