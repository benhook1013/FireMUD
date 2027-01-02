package net.firedevops.firemud.entitymanagement.runtimecatalog;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Owner-local SQL observation for an exclusive, installer-held disposable fixed-demo fixture. */
public final class FixedDemoEntitySqlCoverage {
  private static final List<String> RELATIONS =
      List.of(
          "characters",
          "character_friend",
          "inventory",
          "character_equipment",
          "actor_resource_states",
          "actor_active_conditions",
          "container_instances",
          "item_instances",
          "item_stacks",
          "room_ground_inventory",
          "entity_item",
          "entity_room_population",
          "entity_player_fact",
          "entity_region_health_state",
          "npcs",
          "item_visible_ref_counters",
          "entity_preseeded_actor_runtime_projections",
          "entity_player_created_runtime_projections");

  private final DSLContext owner;
  private final Installation installation;

  public FixedDemoEntitySqlCoverage(DSLContext owner, Installation installation) {
    this.owner = Objects.requireNonNull(owner, "owner");
    this.installation = Objects.requireNonNull(installation, "installation");
  }

  /**
   * Observes precisely the fixed roster under the configured service login. The installer must hold
   * other writers and DDL out of the fixture for the observation and its use. Catalog currentness
   * and workflow exclusion are separate evidence supplied by the owning workflow.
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
      tx.execute("SET LOCAL search_path = pg_catalog, pg_temp");
      requireLimitedSession(tx);
      requireSnapshotOnlyWriteAccess(tx);
      requireExactRuntimeRoster(tx);
      Map<String, Boolean> populated = new LinkedHashMap<>();
      for (String relation : RELATIONS) {
        populated.put(relation, observeRelation(tx, relation));
      }
      return new Evidence(request, installation, Map.copyOf(populated));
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
                     OR r.rolreplication OR r.rolbypassrls OR r.oid IN (d.datdba, n.nspowner)
                     OR EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)) AS limited,
                   NOT has_database_privilege(r.oid, d.oid, 'CREATE,TEMPORARY')
                     AND has_schema_privilege(r.oid, n.oid, 'USAGE')
                     AND NOT has_parameter_privilege(r.oid, 'session_replication_role', 'SET')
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

  // The only permitted relation write is the repository's exact catalog snapshot insert.
  private void requireSnapshotOnlyWriteAccess(DSLContext tx) {
    var permitted =
        tx.fetchOne(
            """
            SELECT s.relkind = 'r' AND s.relpersistence = 'p'
                   AND s.relowner::bigint = ? AND NOT s.relrowsecurity AND NOT s.relforcerowsecurity
                   AND has_table_privilege(s.oid, 'SELECT')
                   AND has_table_privilege(s.oid, 'INSERT')
                   AND NOT has_table_privilege(s.oid, 'UPDATE,DELETE,TRUNCATE,TRIGGER')
                   AND NOT has_any_column_privilege(s.oid, 'UPDATE')
                   AND NOT EXISTS (
                       SELECT FROM pg_class c
                       WHERE c.oid <> s.oid AND c.oid <> 'pg_catalog.pg_settings'::regclass AND
                         CASE
                           WHEN c.relkind = 'S' THEN has_sequence_privilege(c.oid, 'USAGE,UPDATE')
                           WHEN c.relkind IN ('r', 'p', 'f', 'v', 'm') THEN
                             has_table_privilege(c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER')
                             OR has_any_column_privilege(c.oid, 'INSERT,UPDATE')
                           ELSE FALSE
                         END
                   ) AS limited
            FROM pg_class s WHERE s.relnamespace::bigint = ?
              AND s.relname = 'entity_runtime_family_catalog_snapshot'
            """,
            installation.schemaOwnerId(),
            installation.schemaId());
    if (permitted == null || !Boolean.TRUE.equals(permitted.get("limited", Boolean.class))) {
      throw refused("observer has unexpected write access");
    }
  }

  private void requireExactRuntimeRoster(DSLContext tx) {
    var names =
        tx.fetch(
                """
                SELECT relation_name FROM {0}
                WHERE component_name = ''
                  AND family_role IN ('RUNTIME_PAYLOAD', 'MIXED', 'ALLOCATOR', 'PROJECTION')
                """,
                DSL.name(installation.schema(), "entity_runtime_family_classification"))
            .getValues("relation_name", String.class);
    if (names.size() != RELATIONS.size() || !names.containsAll(RELATIONS)) {
      throw refused("installed catalog differs from the exact Entity runtime roster");
    }
  }

  private boolean observeRelation(DSLContext tx, String relation) {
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

    return tx.fetchSingle(
            "SELECT EXISTS (SELECT 1 FROM ONLY {0})", DSL.name(installation.schema(), relation))
        .get(0, Boolean.class);
  }

  private static IllegalStateException refused(String reason) {
    return new IllegalStateException("Fixed-demo Entity SQL coverage refused: " + reason);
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
        throw new IllegalArgumentException("Exact fixed-demo Entity installation required");
      }
    }
  }

  /** Installation-wide row presence only; never a scope, applicability, or cleanup receipt. */
  public record Evidence(
      Request request, Installation installation, Map<String, Boolean> populated) {
    public Evidence {
      populated = Map.copyOf(populated);
    }

    @Override
    public Map<String, Boolean> populated() {
      return Map.copyOf(populated);
    }
  }
}
