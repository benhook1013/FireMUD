package net.firedevops.firemud.automationscripting.runtimecatalog;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Owner-local SQL observation for an exclusive, installer-held disposable fixed-demo fixture. */
public final class FixedDemoAutomationSqlCoverage {
  private static final List<String> RELATIONS =
      List.of(
          "npc_memory",
          "npc_formations",
          "npc_formation_member",
          "faction_standing",
          "script_work_items",
          "plugin_runtime_states",
          "script_event_ingress_audit",
          "script_event_audit",
          "script_handoff_events",
          "script_dead_letter_replay_requests",
          "script_dead_letter_replay_results",
          "plugin_runtime_request_history",
          "plugin_runtime_events",
          "script_patch_pin_projections",
          "script_patch_instance_rollout_projections",
          "script_patch_instance_rollout_events",
          "automation_admission_states",
          "automation_admission_request_history",
          "scripts",
          "script_event_bindings",
          "script_schedule_definitions",
          "factions",
          "script_patch_readiness_projections",
          "script_patch_base_bindings",
          "saga_instance",
          "saga_step",
          "script_schedule_instances");

  private final DSLContext owner;
  private final Installation installation;

  public FixedDemoAutomationSqlCoverage(DSLContext owner, Installation installation) {
    this.owner = Objects.requireNonNull(owner, "owner");
    this.installation = Objects.requireNonNull(installation, "installation");
  }

  /**
   * Observes precisely the fixed roster under the configured service login. The installer must hold
   * other writers and DDL out of the fixture for the observation and its use.
   */
  public Evidence observe(Request request) {
    Objects.requireNonNull(request, "request");
    if (!installation.namespace().equals(request.targetNamespace())) {
      throw refused("catalog request namespace differs from installation");
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw refused("independent owner transaction required");
    }

    return owner.transactionResult(configuration -> {
      DSLContext tx = DSL.using(configuration);
      tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
      tx.execute("SET LOCAL search_path = pg_catalog");
      requireLimitedSession(tx);
      requireCompleteBlockingRoster(tx);
      for (String relation : RELATIONS) {
        requireEmptyRelation(tx, relation);
      }
      return new Evidence(request, installation);
    });
  }

  private void requireLimitedSession(DSLContext tx) {
    var session =
        tx.fetchOne(
            """
            SELECT d.oid::bigint AS database_id, n.oid::bigint AS schema_id,
                   n.nspowner::bigint AS schema_owner_id, r.oid::bigint AS login_id,
                   current_setting('transaction_isolation') = 'repeatable read'
                     AND current_setting('transaction_read_only') = 'on' AS isolated,
                   r.rolcanlogin AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb
                     OR r.rolreplication OR r.rolbypassrls OR r.oid = d.datdba
                     OR EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)) AS limited,
                   NOT has_database_privilege(r.oid, d.oid, 'CREATE,TEMPORARY')
                     AND has_schema_privilege(r.oid, n.oid, 'USAGE')
                     AND NOT EXISTS (
                       SELECT FROM pg_namespace s
                       WHERE has_schema_privilege(r.oid, s.oid, 'CREATE')
                     ) AS read_only_schema
            FROM pg_database d
            JOIN pg_namespace n ON n.nspname = ?
            JOIN pg_roles r ON r.rolname = session_user AND r.rolname = current_user
            JOIN pg_stat_activity a ON a.pid = pg_backend_pid() AND a.usesysid = r.oid
            WHERE d.datname = current_database() AND d.datname = ? AND r.rolname = ?
            """,
            installation.schema(),
            installation.database(),
            installation.login());
    if (session == null
        || installation.databaseId() != session.get("database_id", Long.class)
        || installation.schemaId() != session.get("schema_id", Long.class)
        || installation.schemaOwnerId() != session.get("schema_owner_id", Long.class)
        || installation.loginId() != session.get("login_id", Long.class)) {
      throw refused("database, schema or authenticated login identity differs");
    }
    if (!Boolean.TRUE.equals(session.get("isolated", Boolean.class))
        || !Boolean.TRUE.equals(session.get("limited", Boolean.class))
        || !Boolean.TRUE.equals(session.get("read_only_schema", Boolean.class))) {
      throw refused("session role or schema access is not read-only limited");
    }
  }

  private void requireCompleteBlockingRoster(DSLContext tx) {
    var installedBlocking =
        tx.fetch(
                """
                SELECT DISTINCT relation_name
                FROM {0}
                WHERE fresh_disposition IN (
                  'STATE_CLASS_UNKNOWN_BLOCKING','NAMESPACE_MAPPING_BLOCKING',
                  'OWNERSHIP_DRIFT_BLOCKING','RUNTIME_EVIDENCE_BLOCKING'
                )
                """,
                DSL.name(installation.schema(), "automation_runtime_family_classification"))
            .getValues("relation_name", String.class);
    if (installedBlocking.isEmpty() || !RELATIONS.containsAll(installedBlocking)) {
      throw refused("installed catalog has an uncovered blocking relation");
    }
  }

  private void requireEmptyRelation(DSLContext tx, String relation) {
    var row =
        tx.fetchOne(
            """
            SELECT c.oid::bigint AS relation_id,
                   c.relkind = 'r' AND c.relpersistence = 'p'
                     AND c.relowner::bigint = ?
                     AND NOT EXISTS (
                       SELECT FROM pg_inherits i WHERE c.oid IN (i.inhrelid, i.inhparent)
                     )
                     AND NOT pg_has_role(current_user, c.relowner, 'MEMBER') AS ordinary,
                   c.relrowsecurity OR c.relforcerowsecurity AS row_security,
                   has_table_privilege(c.oid, 'SELECT') AS readable,
                   has_table_privilege(c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE')
                     OR has_any_column_privilege(c.oid, 'INSERT,UPDATE') AS writable
            FROM pg_class c
            WHERE c.relnamespace::bigint = ? AND c.relname = ?
            """,
            installation.schemaOwnerId(),
            installation.schemaId(),
            relation);
    if (row == null
        || !installation.relationIds().get(relation).equals(row.get("relation_id", Long.class))
        || !Boolean.TRUE.equals(row.get("ordinary", Boolean.class))) {
      throw refused("installed ordinary relation identity differs for " + relation);
    }
    if (!Boolean.FALSE.equals(row.get("row_security", Boolean.class))
        || !Boolean.TRUE.equals(row.get("readable", Boolean.class))
        || !Boolean.FALSE.equals(row.get("writable", Boolean.class))) {
      throw refused("relation is not wholly readable without direct writes for " + relation);
    }

    boolean populated =
        tx.fetchSingle(
                "SELECT EXISTS (SELECT 1 FROM ONLY {0})", DSL.name(installation.schema(), relation))
            .get(0, Boolean.class);
    if (populated) {
      throw refused("installed relation contains rows: " + relation);
    }
  }

  private static IllegalStateException refused(String reason) {
    return new CoverageRefusal("Fixed-demo Automation SQL coverage refused: " + reason);
  }

  // Only fixed, owner-generated reasons and the closed relation roster are diagnostic-safe.
  static final class CoverageRefusal extends IllegalStateException {
    private CoverageRefusal(String message) {
      super(message);
    }
  }

  /** Expected identities recorded by the installer in the exclusive disposable database. */
  public record Installation(
      String namespace,
      String database,
      long databaseId,
      String schema,
      long schemaId,
      long schemaOwnerId,
      String login,
      long loginId,
      Map<String, Long> relationIds) {
    public Installation {
      Objects.requireNonNull(database, "database");
      Objects.requireNonNull(schema, "schema");
      Objects.requireNonNull(login, "login");
      relationIds = Map.copyOf(relationIds);
      if (!GrpcPeerIdentity.isValidNamespace(namespace)
          || database.isBlank()
          || schema.isBlank()
          || login.isBlank()
          || databaseId <= 0
          || schemaId <= 0
          || schemaOwnerId <= 0
          || loginId <= 0
          || relationIds.size() != RELATIONS.size()
          || !relationIds.keySet().containsAll(RELATIONS)
          || relationIds.values().stream().anyMatch(id -> id <= 0)
          || relationIds.values().stream().distinct().count() != RELATIONS.size()) {
        throw new IllegalArgumentException("Exact fixed-demo Automation installation required");
      }
    }
  }

  /** SQL facts observed for the request and installation's exact roster only. */
  public record Evidence(Request request, Installation installation) {}
}
