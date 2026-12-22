"""Provision the limited issuer-bootstrap SQL owner in the disposable installed database."""

import json
import secrets

from kind_native_backing import require, run, write_private

ROLE = "game_session_fixture_issuer_owner"
SCHEMA = "game_session_service"
_PREFIX = f"{SCHEMA}.game_session_canonical_"

# PostgreSQL needs an UPDATE grant on at least one column for SELECT FOR UPDATE/SHARE.
# Immutable-row triggers retain their original checks. A fresh empty-cohort bootstrap locks
# only these named rows and writes only the listed owner tables and counters.
_READ_INSERT_LOCK = {
    "issuer_layout_bootstrap_control": "issuer_id",
    "issuer_layout_bootstrap_intent": "operation_id",
    "issuer_partition_build_plan": "bootstrap_operation_id",
    "issuer_partition_mutation_head": "state",
    "issuer_bootstrap_partition_proof": "bootstrap_operation_id",
    "issuer_bootstrap_coverage_counter": "last_issued_coverage_generation,counter_version,updated_at",
    "issuer_installed_anchor": "issuer_id",
    "issuer_admission_control": "issuer_id",
    "issuer_admission_operation": "operation_id",
}
_READ_ONLY = (
    "issuer_layout_bootstrap_cohort_row", "issuer_partition_build_cohort_row",
    "issuer_partition_build_member_work", "issuer_partition_build_blocker",
    "issuer_bootstrap_member_operation", "gameplay_binding_inventory", "binding_transition",
    "issuer_partition_reservation", "binding_account_index_obligation", "binding_issuer_index_obligation",
    "binding_region_bridge_obligation",
)
_READ_OR_LOCK = (
    "GRANT SELECT (singleton_id,inventory_revision), UPDATE (singleton_id) ON binding_inventory_clock",
    "GRANT SELECT, UPDATE (singleton_id) ON binding_legacy_disposition",
    "GRANT SELECT, UPDATE (last_live_barrier_epoch,updated_at) ON issuer_admission_epoch_counter",
    "GRANT SELECT (issuer_id) ON issuer_binding_local_operation",
    "GRANT SELECT (expected_revision,successor_revision) ON issuer_partition_mutation",
)


def issuer_storage_grants():
    return "\n".join((
        f"GRANT CONNECT ON DATABASE {SCHEMA} TO {ROLE};",
        f"GRANT USAGE ON SCHEMA {SCHEMA} TO {ROLE};",
        *(f"GRANT SELECT, INSERT, UPDATE ({columns}) ON {_PREFIX}{table} TO {ROLE};"
          for table, columns in _READ_INSERT_LOCK.items()),
        *(f"GRANT SELECT ON {_PREFIX}{table} TO {ROLE};" for table in _READ_ONLY),
        *(f"{rule.replace(' ON ', ' ON ' + _PREFIX)} TO {ROLE};" for rule in _READ_OR_LOCK),
    ))


def provision_issuer_storage(scope):
    """Leave the installed first-OPEN role and its exact readback unchanged."""
    from kind_smoke_legacy_migration import verify_runtime_migration

    installed = json.loads((scope.artifacts / "postgres-installation-receipt.json").read_bytes())
    require(
        installed["nodeUid"] == scope.node_uid and installed["namespaceUid"] == scope.namespace_uid,
        "Issuer storage requires the exact installed scope",
    )
    scope.check_pod("postgres", installed["podUid"], installed["image"])
    migration = installed["gameSessionMigration"]
    require(migration["legacyDisposition"] == "VERIFIED", "Issuer storage requires VERIFIED legacy disposition")
    verify_runtime_migration(scope.kube, migration, installed)

    password = secrets.token_hex(32)
    command = scope.kube + ["exec", "-i", "postgres", "--"]
    options = ["-qAXt", "-v", "ON_ERROR_STOP=1", "-d", SCHEMA]
    admin = command + ["psql", "-U", "postgres", *options]
    run(admin, (
        "\\set password " + password + "\nBEGIN;\n"
        f"CREATE ROLE {ROLE} LOGIN NOINHERIT PASSWORD :'password';\n"
        + issuer_storage_grants() + "\nCOMMIT;\n"
    ))
    authenticated = command + [
        "sh", "-ceu", 'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"',
        "psql", "-h", "127.0.0.1", "-U", ROLE, *options,
    ]
    boundary = run(authenticated, password + "\nBEGIN READ ONLY;\n"
        "SELECT current_user, NOT (rolsuper OR rolinherit OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls),"
        " NOT EXISTS (SELECT 1 FROM pg_auth_members WHERE member = pg_roles.oid),"
        f" NOT has_schema_privilege(current_user, '{SCHEMA}', 'CREATE'),"
        f" NOT has_table_privilege(current_user, '{_PREFIX}gameplay_binding_inventory', 'INSERT'),"
        f" NOT has_table_privilege(current_user, '{_PREFIX}issuer_partition_mutation', 'INSERT')"
        " FROM pg_roles WHERE rolname=current_user;\nCOMMIT;\n").strip()
    require(boundary == f"{ROLE}|t|t|t|t|t", "The issuer SQL role exceeded its disposable ownership boundary")
    scope.check_pod("postgres", installed["podUid"], installed["image"])
    write_private(scope.artifacts / "game-session/issuer-runtime.password", password + "\n")
    return scope.receipt(
        "game-session/issuer-runtime-role.json",
        {"postgresPodUid": installed["podUid"], "role": ROLE, "legacyDisposition": "VERIFIED"},
    )


def read_committed_issuer(scope, seconds):
    """Read the owner completion witness, then independently reread matching SQL."""
    from hashlib import md5, sha256
    from uuid import UUID

    from kind_installed_issuer_hold import issuer_completion_digest, read_issuer_completion

    capability = (scope.root / "capability.json").read_bytes()
    capability_digest = sha256(capability).hexdigest()
    request = str(UUID(
        bytes=md5(f"firemud:installed-issuer-bootstrap/v1:{capability_digest}".encode("ascii"), usedforsecurity=False).digest(),
        version=3,
    ))
    layout = (scope.root / "coordination-hold/issuer-layout.json").read_bytes()
    layout_digest = "sha256:" + sha256(layout).hexdigest()
    witness = read_issuer_completion(scope.root / "coordination-hold/issuer/qualified-completion-digest")
    if witness is None:
        return None
    query = f"""
BEGIN READ ONLY;
SELECT row_to_json(proof) FROM (
    SELECT c.issuer_id, c.state, c.live_barrier_epoch, c.bootstrap_request_id,
           c.bootstrap_operation_id, a.exact_anchor_digest, a.partition_proof_root_digest,
           c.account_issuer_auth_generation, c.account_checkpoint_digest,
           c.account_source_event_digest, a.layout_descriptor_digest, a.incarnation_digest,
           p.exact_physical_field_set_digest, p.physical_binding_count
    FROM {_PREFIX}issuer_admission_control c
    JOIN {_PREFIX}issuer_installed_anchor a USING (issuer_id, bootstrap_operation_id, bootstrap_request_id)
    JOIN {_PREFIX}issuer_bootstrap_partition_proof p
      USING (issuer_id, bootstrap_operation_id, bootstrap_request_id)
    WHERE c.issuer_id = 'firemud-account-service' AND c.state = 'OPEN'
      AND c.current_operation_kind = 'INITIAL_ANCHOR_INSTALL'
      AND c.current_operation_id = a.bootstrap_operation_id
      AND c.anchor_exact_digest = a.exact_anchor_digest AND c.anchor_exact_bytes = a.exact_anchor_bytes
      AND c.stable_incarnation_digest = a.incarnation_digest AND a.anchor_state = 'INITIAL_INSTALLED'
      AND c.bootstrap_request_id = :'request'::uuid
      AND a.layout_version = 1 AND a.partition_count = 1 AND a.partition_capacity = 128
      AND a.layout_descriptor_digest = :'layout' AND p.layout_descriptor_digest = :'layout'
      AND p.partition_id = 0 AND p.proof_state = 'EXACT_PHYSICAL_READBACK'
      AND p.physical_binding_count = 0 AND p.physical_reservation_count = 0
      AND a.source_checkpoint_digest = c.account_checkpoint_digest
      AND p.source_checkpoint_digest = c.account_checkpoint_digest
      AND p.incarnation_digest = a.incarnation_digest
      AND a.source_event_digest IS NOT DISTINCT FROM c.account_source_event_digest
      AND p.source_event_digest IS NOT DISTINCT FROM c.account_source_event_digest
) proof;
COMMIT;
"""
    raw = run(list(scope.kubectl(
        "exec", "-i", "postgres", "--", "psql", "-qAXt", "-U", "postgres",
        "-d", SCHEMA, "-v", "ON_ERROR_STOP=1", "-v", f"request={request}", "-v", f"layout={layout_digest}",
    )), query, timeout=seconds).strip()
    if not raw:
        return None
    proof = json.loads(raw)
    expected = issuer_completion_digest(capability_digest, [
        str(proof["bootstrap_request_id"]), str(proof["bootstrap_operation_id"]),
        str(proof["live_barrier_epoch"]), proof["exact_anchor_digest"], proof["layout_descriptor_digest"],
        proof["incarnation_digest"], proof["partition_proof_root_digest"],
        proof["account_checkpoint_digest"], proof["account_source_event_digest"] or "-",
    ])
    require(witness == expected, "Issuer completion differs from current SQL owner evidence")
    proof["owner_completion_digest"] = witness
    return proof
