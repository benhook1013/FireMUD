package net.firedevops.firemud.automationscripting.runtimecatalog;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Owner-local fixed Demo proof. Call only with the authenticated installation fence already held.
 */
public final class AutomationDemoNpcWriterInterlock {
  private static final List<String> FAMILIES =
      List.of("npc_formation_member", "npc_formations", "npc_memory");
  private static final String FIXED_PRESET = "firemud-demo-topology-v1";

  private final DSLContext dsl;
  private final TransactionTemplate heldTransaction;

  public AutomationDemoNpcWriterInterlock(DSLContext dsl, PlatformTransactionManager transactions) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    heldTransaction = new TransactionTemplate(transactions);
    heldTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    heldTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    heldTransaction.setTimeout(12);
  }

  /**
   * Runs the consumer synchronously while the exact census is protected by owner table locks. The
   * installation read must be supplied by the authenticated World owner under its own fence. The
   * census has no authority after the callback or outside this backing.
   */
  public void withHeldCensus(
      Binding expected, Supplier<Binding> installedOwnerRead, Consumer<Census> consume) {
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(consume, "consume");
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw refused("Demo census requires an independent owner transaction");
    }
    heldTransaction.executeWithoutResult(status -> {
      requireExactInstallation(expected, installedOwnerRead);
      verifyBacking(expected);
      dsl.execute("SET LOCAL lock_timeout = '2s'");
      dsl.execute(
          "LOCK TABLE {0}, {1}, {2} IN SHARE MODE",
          table(expected, FAMILIES.get(0)),
          table(expected, FAMILIES.get(1)),
          table(expected, FAMILIES.get(2)));
      verifyCatalog(expected);
      verifyWorkloadRoles(expected);
      Census census = readCensus(expected);
      if (census.memoryRows() != 0
          || census.formationRows() != 0
          || census.memberRows() != 0
          || census.memberParentReferences() != 0) {
        throw refused("Retained NPC state requires an owner disposition");
      }
      requireExactInstallation(expected, installedOwnerRead);
      consume.accept(census);
    });
  }

  private static void requireExactInstallation(Binding expected, Supplier<Binding> ownerRead) {
    if (!expected.equals(ownerRead.get())) {
      throw refused("Fixed Demo installation binding changed");
    }
  }

  private void verifyBacking(Binding expected) {
    var database =
        dsl.fetchOne(
            """
            SELECT d.oid::bigint AS oid, d.datname::text AS database,
                   pg_get_userbyid(d.datdba) AS owner, current_user::text AS actor,
                   session_user::text AS login
            FROM pg_catalog.pg_database d WHERE d.datname = current_database()
            """);
    if (database == null
        || !Objects.equals(expected.databaseOid(), database.get("oid", Long.class))
        || !expected.database().equals(database.get("database", String.class))
        || !expected.maintenanceRole().equals(database.get("owner", String.class))
        || !expected.maintenanceRole().equals(database.get("actor", String.class))
        || !expected.maintenanceRole().equals(database.get("login", String.class))) {
      throw refused("Fixed Demo backing or maintenance identity changed");
    }
  }

  private void verifyCatalog(Binding expected) {
    var row =
        dsl.fetchOne(
            """
            SELECT catalog_bytes, catalog_digest,
                   {0}.automation_runtime_family_catalog_bytes(catalog_epoch) AS current_bytes
            FROM {1}
            WHERE {0}.automation_runtime_family_catalog_installed()
            ORDER BY catalog_epoch DESC LIMIT 1
            """,
            DSL.name(expected.schema()),
            table(expected, "automation_runtime_family_catalog_epoch"));
    if (row == null || !expected.catalogDigest().equals(row.get("catalog_digest", String.class))) {
      throw refused("Automation catalog epoch is unavailable or changed");
    }
    byte[] sealed = row.get("catalog_bytes", byte[].class);
    byte[] current = row.get("current_bytes", byte[].class);
    var catalog = AutomationRuntimeFamilyCatalog.fromStored(sealed);
    if (!Arrays.equals(sealed, current)
        || !expected.catalogDigest().equals(catalog.digest())
        || catalog.catalogEpoch() != expected.catalogEpoch()
        || !catalog.families().stream()
            .filter(family -> family.component().isEmpty())
            .map(AutomationRuntimeFamilyCatalog.Family::relation)
            .toList()
            .containsAll(FAMILIES)) {
      throw refused("Automation catalog epoch is unavailable or changed");
    }
  }

  private void verifyWorkloadRoles(Binding expected) {
    List<String> connected =
        dsl.fetch(
                """
                SELECT rolname::text FROM pg_catalog.pg_roles
                WHERE rolcanlogin AND rolname <> ?
                  AND has_database_privilege(oid, current_database(), 'CONNECT')
                ORDER BY rolname::text COLLATE "C"
                """,
                expected.maintenanceRole())
            .getValues(0, String.class);
    if (!expected.workloadRoles().equals(connected)) {
      throw refused("Fixed Demo backing has missing or unexpected workload identities");
    }

    for (String role : connected) {
      Boolean restricted =
          dsl.fetchSingle(
                  """
                  SELECT NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
                    AND NOT has_database_privilege(r.oid, current_database(), 'CREATE')
                    AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
                    AND NOT EXISTS (
                      SELECT FROM pg_catalog.pg_namespace n
                      WHERE n.nspname NOT IN ('pg_catalog', 'pg_toast', 'information_schema')
                        AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
                        AND has_schema_privilege(r.oid, n.oid, 'CREATE'))
                    AND NOT EXISTS (
                      SELECT FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                      WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
                        AND p.prosecdef AND has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                    AND NOT EXISTS (
                      SELECT FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                      WHERE n.nspname NOT IN ('pg_catalog', 'pg_toast', 'information_schema')
                        AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
                        AND (c.relkind = 'v' OR c.relhasrules)
                        AND (has_table_privilege(r.oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE')
                            OR has_any_column_privilege(r.oid, c.oid, 'INSERT, UPDATE')))
                    AND NOT EXISTS (
                      SELECT FROM pg_catalog.pg_class c
                      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                      WHERE n.nspname = ? AND c.relname IN ('npc_memory', 'npc_formations', 'npc_formation_member')
                        AND (c.relkind <> 'r' OR pg_get_userbyid(c.relowner) <> ?
                            OR has_table_privilege(r.oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE, TRIGGER')
                            OR has_any_column_privilege(r.oid, c.oid, 'INSERT, UPDATE')))
                  FROM pg_catalog.pg_roles r WHERE r.rolname = ?
                  """,
                  expected.schema(),
                  expected.maintenanceRole(),
                  role)
              .get(0, Boolean.class);
      if (!Boolean.TRUE.equals(restricted)) {
        throw refused("Automation workload role is not restricted to the fixed Demo boundary");
      }
    }
  }

  private Census readCensus(Binding binding) {
    var row =
        dsl.fetchSingle(
            """
            SELECT (SELECT count(*) FROM {0}) AS memory,
                   (SELECT count(*) FROM {1}) AS formations,
                   (SELECT count(*) FROM {2}) AS members,
                   (SELECT count(*) FROM {2} m JOIN {1} f ON f.id = m.formation_id) AS member_parents
            """,
            table(binding, "npc_memory"),
            table(binding, "npc_formations"),
            table(binding, "npc_formation_member"));
    return new Census(
        binding,
        row.get("memory", Long.class),
        row.get("formations", Long.class),
        row.get("members", Long.class),
        row.get("member_parents", Long.class));
  }

  private static org.jooq.Name table(Binding binding, String relation) {
    return DSL.name(binding.schema(), relation);
  }

  private static IllegalStateException refused(String reason) {
    return new IllegalStateException(reason);
  }

  /** Supplied by the installation owner. All scope is exact and limited to the isolated preset. */
  public record Binding(
      UUID installationId,
      UUID tenantId,
      UUID namespaceId,
      UUID gameInstanceId,
      String scope,
      String releaseDigest,
      String worldImageDigest,
      String preset,
      String presetDigest,
      String backingDigest,
      long exclusionGeneration,
      boolean freshWithoutImport,
      String database,
      long databaseOid,
      String schema,
      String maintenanceRole,
      List<String> workloadRoles,
      long catalogEpoch,
      String catalogDigest) {
    public Binding {
      if (List.of(installationId, tenantId, namespaceId, gameInstanceId).stream()
              .anyMatch(id -> id.getMostSignificantBits() == 0 && id.getLeastSignificantBits() == 0)
          || !"ISOLATED".equals(scope)
          || !FIXED_PRESET.equals(preset)
          || databaseOid <= 0
          || catalogEpoch <= 0
          || exclusionGeneration <= 0
          || !freshWithoutImport
          || !List.of(database, schema, maintenanceRole).stream()
              .allMatch(name -> name.matches("[a-z][a-z0-9_]{0,62}"))
          || !List.of(releaseDigest, worldImageDigest, presetDigest, backingDigest, catalogDigest)
              .stream()
              .allMatch(digest -> digest.matches("sha256:[0-9a-f]{64}"))) {
        throw new IllegalArgumentException("Incomplete fixed Demo owner binding");
      }
      List<String> roles = List.copyOf(workloadRoles);
      workloadRoles = roles.stream().sorted().distinct().toList();
      if (roles.isEmpty()
          || roles.size() != workloadRoles.size()
          || workloadRoles.contains(maintenanceRole)
          || !workloadRoles.stream().allMatch(name -> name.matches("[a-z][a-z0-9_]{0,62}"))) {
        throw new IllegalArgumentException("Exact workload identities are required");
      }
    }
  }

  public record Census(
      Binding binding,
      long memoryRows,
      long formationRows,
      long memberRows,
      long memberParentReferences) {}
}
