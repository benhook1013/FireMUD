"""Provision the INITIAL Account barrier SQL role for disposable installed smoke."""

import json
import secrets

from kind_native_backing import require, run, write_private

ROLE = "game_session_fixture_initial_account"
PASSWORD = "game-session/initial-account-runtime.password"
SCHEMA = "game_session_service"
_CANONICAL = "game_session_canonical_"
_INITIALIZER = _CANONICAL + "initial_account_barrier_initializer"
_TARGET = _CANONICAL + "initial_account_barrier_target"
_CONTROL = _CANONICAL + "account_coverage_control"
_MAPPING = _CANONICAL + "tenant_gameplay_tag"
_CLOCK = _CANONICAL + "binding_inventory_clock"
_LEGACY = _CANONICAL + "binding_legacy_disposition"
_JOURNAL = "game_session_initial_gameplay_login_journal"
_INITIALIZER_INSERT = (
    "initializer_id", "original_request_id", "original_caller_context_id", "original_attempt_fence",
    "account_id", "account_login_evidence_digest", "source_control_state", "source_control_epoch",
    "inventory_snapshot_revision", "source_control_digest",
)
_TARGET_INSERT = (
    "initializer_id", "original_request_id", "account_id", "target_ordinal", "tenant_id",
    "playable_state_namespace_id", "target_state",
)
_TARGET_EVIDENCE = (
    "before_accepted_attestation_digest", "before_incarnation_digest",
    "before_source_payload_digest", "before_observation_issued_at_epoch_millis",
    "before_observation_observed_at_epoch_millis", "before_observation_expires_at_epoch_millis",
    "installed_fields_digest",
)
_MAPPING_INSERT = ("tenant_id", "allocation_version", "tenant_gameplay_tag")

# The initializer reads complete control and legacy disposition rows. Other reads name their
# columns or only establish existence. An UPDATE column also authorizes the explicit row locks.
_TABLE_SELECT = (_CONTROL, _LEGACY)
_COLUMN_GRANTS = {
    "SELECT": {
        _INITIALIZER: _INITIALIZER_INSERT,
        _TARGET: (*_TARGET_INSERT, *_TARGET_EVIDENCE),
        _MAPPING: _MAPPING_INSERT,
        _CLOCK: ("singleton_id", "inventory_revision"),
        _JOURNAL: (
            "request_id", "caller_context_id", "expected_attempt_fence", "abandoned",
            "verified_token_jti", "verified_token_sha256", "verified_token_generation",
            "verified_issuance_fence",
        ),
        _CANONICAL + "gameplay_binding_inventory": ("binding_ref",),
        _CANONICAL + "binding_transition": ("transition_id",),
        _CANONICAL + "account_coverage_operation": ("operation_id",),
        "game_session_tenant_canonical_claim": (
            "target_namespace", "canonical_tenant_id", "association_kind",
            "association_operation_id", "association_request_id",
        ),
        "game_session_fresh_tenant_association": (
            "target_namespace", "canonical_tenant_id", "association_kind",
            "association_operation_id", "association_request_id",
        ),
        "game_session_retained_tenant_association": (
            "target_namespace", "canonical_tenant_id", "operation_id", "association_request_id",
        ),
    },
    "INSERT": {
        _CONTROL: ("account_id", "state", "last_operation_fence"),
        _INITIALIZER: _INITIALIZER_INSERT,
        _TARGET: _TARGET_INSERT,
        _MAPPING: _MAPPING_INSERT,
    },
    "UPDATE": {
        _TARGET: ("target_state", *_TARGET_EVIDENCE, "completed_at"),
        _CLOCK: ("singleton_id",),
        _CONTROL: ("account_id",),
        _INITIALIZER: ("initializer_id",),
        _LEGACY: ("singleton_id",),
        _MAPPING: ("tenant_id",),
        _JOURNAL: ("request_id",),
    },
}


# Invoker-only validation called by the original actor CHECK and deferred bridge trigger.
ORIGINAL_ACTOR_VALIDATORS = (
    ("gs_original_actor_origin_valid(uuid,text,jsonb)", "i"),
    ("gs_player_created_origin_valid(jsonb)", "i"),
    (
        (
            "gs_region_bridge_original_preparation_matches("
            "game_session_service.game_session_canonical_binding_region_bridge_obligation)"
        ),
        "s",
    ),
)


def _grants(role, table_select, column_grants, sequence_usage=(), function_execute=()):
    return "\n".join((
        f"GRANT CONNECT ON DATABASE {SCHEMA} TO {role};",
        f"GRANT USAGE ON SCHEMA {SCHEMA} TO {role};",
        *(f"GRANT SELECT ON {SCHEMA}.{table} TO {role};" for table in table_select),
        *(f"GRANT USAGE ON SEQUENCE {SCHEMA}.{sequence} TO {role};" for sequence in sequence_usage),
        *(f"GRANT EXECUTE ON FUNCTION {SCHEMA}.{function} TO {role};" for function, _ in function_execute),
        *(
            f"GRANT {privilege} ({', '.join(columns)}) ON {SCHEMA}.{table} TO {role};"
            for privilege, tables in column_grants.items()
            for table, columns in tables.items()
        ),
    ))


def _role_readback(role, table_select, column_grants, sequence_usage=(), function_execute=()):
    table_select_values = ", ".join(f"('{table}')" for table in table_select)
    column_grant_values = ",\n    ".join(
        f"('{table}', '{column}', '{privilege}')"
        for privilege, tables in column_grants.items()
        for table, columns in tables.items()
        for column in columns
    )
    sequence_usage_query = (
        "VALUES " + ", ".join(f"('{sequence}')" for sequence in sequence_usage)
        if sequence_usage else "SELECT NULL::text WHERE false"
    )
    function_execute_query = (
        "VALUES " + ", ".join(
            f"('{SCHEMA}.{function}', '{volatility}')" for function, volatility in function_execute
        )
        if function_execute else "SELECT NULL::text, NULL::text WHERE false"
    )
    return f"""
WITH table_select(table_name) AS (VALUES {table_select_values}),
sequence_usage(sequence_name) AS ({sequence_usage_query}),
function_execute(signature, volatility) AS ({function_execute_query}),
column_grants(table_name, column_name, privilege) AS (VALUES
    {column_grant_values}
), relations AS (
    SELECT c.oid, c.relname, c.relowner, c.relkind
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = '{SCHEMA}' AND c.relkind IN ('r','p','v','m','f','S')
), columns AS (
    SELECT r.oid, r.relname, a.attnum, a.attname
    FROM relations r JOIN pg_attribute a ON a.attrelid = r.oid
    WHERE r.relkind <> 'S' AND a.attnum > 0 AND NOT a.attisdropped
)
SELECT current_database() = '{SCHEMA}' AND current_user = '{role}' AND session_user = current_user
    AND r.rolcanlogin
    AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid)
    AND has_database_privilege(current_database(), 'CONNECT')
    AND NOT has_database_privilege(current_database(), 'CREATE')
    AND has_schema_privilege('{SCHEMA}', 'USAGE')
    AND NOT EXISTS (
        SELECT FROM pg_namespace n WHERE n.nspname IN ('{SCHEMA}', 'game_session_first_open_fixture', 'public')
          AND (n.nspowner = r.oid OR has_schema_privilege(n.oid, 'CREATE'))
    )
    AND NOT EXISTS (
        SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname IN ('{SCHEMA}', 'game_session_first_open_fixture', 'public')
          AND (p.proowner = r.oid OR (p.prosecdef AND has_function_privilege(p.oid, 'EXECUTE')))
    )
    AND NOT EXISTS (
        SELECT FROM function_execute f LEFT JOIN pg_proc p ON p.oid = to_regprocedure(f.signature)
        WHERE p.oid IS NULL OR p.prosecdef OR p.provolatile::text <> f.volatility
          OR NOT has_function_privilege(p.oid, 'EXECUTE')
          OR has_function_privilege(p.oid, 'EXECUTE WITH GRANT OPTION')
    )
    AND NOT EXISTS (
        SELECT FROM table_select s LEFT JOIN relations t ON t.relname = s.table_name
        WHERE t.oid IS NULL OR t.relkind <> 'r' OR NOT has_table_privilege(t.oid, 'SELECT')
    )
    AND NOT EXISTS (
        SELECT FROM sequence_usage s LEFT JOIN relations t ON t.relname = s.sequence_name
        WHERE t.oid IS NULL OR t.relkind <> 'S' OR NOT has_sequence_privilege(t.oid, 'USAGE')
    )
    AND NOT EXISTS (
        SELECT FROM column_grants g LEFT JOIN columns c
          ON c.relname = g.table_name AND c.attname = g.column_name
        WHERE c.oid IS NULL OR NOT has_column_privilege(c.oid, c.attnum, g.privilege)
    )
    AND NOT EXISTS (
        SELECT FROM relations t
        WHERE t.relowner = r.oid
          OR CASE WHEN t.relkind = 'S' THEN has_sequence_privilege(t.oid, 'SELECT,UPDATE,USAGE WITH GRANT OPTION')
             OR (has_sequence_privilege(t.oid, 'USAGE') <>
                 EXISTS (SELECT FROM sequence_usage s WHERE s.sequence_name = t.relname))
             ELSE has_table_privilege(t.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
               OR has_table_privilege(t.oid, 'SELECT WITH GRANT OPTION')
               OR (has_table_privilege(t.oid, 'SELECT') <>
                   EXISTS (SELECT FROM table_select s WHERE s.table_name = t.relname))
             END
    )
    AND NOT EXISTS (
        SELECT FROM columns c
        CROSS JOIN (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('REFERENCES')) AS p(privilege)
        WHERE has_column_privilege(c.oid, c.attnum, p.privilege || ' WITH GRANT OPTION')
          OR has_column_privilege(c.oid, c.attnum, p.privilege) <>
             ((p.privilege = 'SELECT' AND EXISTS (SELECT FROM table_select s WHERE s.table_name = c.relname))
              OR EXISTS (SELECT FROM column_grants g
                         WHERE g.table_name = c.relname AND g.column_name = c.attname AND g.privilege = p.privilege))
    )
FROM pg_roles r WHERE r.rolname = current_user;
"""


def provision_initial_account_storage(scope):
    """Create and verify the named INITIAL-only role in the pinned disposable PostgreSQL Pod."""
    return provision_pinned_game_session_storage(
        scope,
        role=ROLE,
        password_path=PASSWORD,
        receipt_path="game-session/initial-account-runtime-role.json",
        table_select=_TABLE_SELECT,
        column_grants=_COLUMN_GRANTS,
    )


def provision_pinned_game_session_storage(
    scope, *, role, password_path, receipt_path, table_select, column_grants, sequence_usage=(),
    function_execute=(),
):
    """Install an enumerated disposable SQL role and verify its effective privileges as that role."""
    from kind_smoke_legacy_migration import verify_runtime_migration

    scope.check_scope()
    installed = json.loads((scope.artifacts / "postgres-installation-receipt.json").read_bytes())
    require(
        installed["nodeUid"] == scope.node_uid and installed["namespaceUid"] == scope.namespace_uid,
        f"{role} storage requires the exact installed scope",
    )
    migration = installed["gameSessionMigration"]
    require(migration["legacyDisposition"] == "VERIFIED", f"{role} storage requires VERIFIED legacy disposition")
    scope.check_pod("postgres", installed["podUid"], installed["image"])
    verify_runtime_migration(scope.kube, migration, installed)
    scope.check_pod("postgres", installed["podUid"], installed["image"])

    password = secrets.token_hex(32)
    command = scope.kube + ["exec", "-i", "postgres", "--"]
    options = ["-qAXt", "-v", "ON_ERROR_STOP=1", "-d", SCHEMA]
    admin = command + ["psql", "-U", "postgres", *options]
    run(admin, (
        f"\\set password {password}\nBEGIN;\n"
        f"CREATE ROLE {role} LOGIN NOINHERIT PASSWORD :'password';\n"
        + _grants(role, table_select, column_grants, sequence_usage, function_execute) + "\nCOMMIT;\n"
    ))
    scope.check_pod("postgres", installed["podUid"], installed["image"])

    authenticated = command + [
        "sh", "-ceu", 'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"',
        "psql", "-h", "127.0.0.1", "-U", role, *options,
    ]
    boundary_sql = _role_readback(role, table_select, column_grants, sequence_usage, function_execute)
    boundary = run(authenticated, f"{password}\nBEGIN READ ONLY;\n{boundary_sql}\nCOMMIT;\n")
    require(boundary.strip() == "t", f"{role} exceeded or lacked its disposable privileges")
    scope.check_pod("postgres", installed["podUid"], installed["image"])
    write_private(scope.artifacts / password_path, password + "\n")
    return scope.receipt(
        receipt_path,
        {"postgresPodUid": installed["podUid"], "role": role, "legacyDisposition": "VERIFIED"},
    )
