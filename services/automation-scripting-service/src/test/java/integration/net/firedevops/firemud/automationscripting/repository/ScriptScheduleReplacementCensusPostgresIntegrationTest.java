package net.firedevops.firemud.automationscripting.repository;

import static net.firedevops.firemud.automationscripting.jooq.tables.ScriptScheduleInstances.SCRIPT_SCHEDULE_INSTANCES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import net.firedevops.firemud.automationscripting.entity.ScriptScheduleInstance;
import net.firedevops.firemud.automationscripting.repository.ScriptScheduleInstanceRepository.DurableSchedulePin;
import net.firedevops.firemud.automationscripting.repository.ScriptScheduleInstanceRepository.ReplacementSourceSchedule;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class ScriptScheduleReplacementCensusPostgresIntegrationTest {
  private static final DurableSchedulePin PIN = new DurableSchedulePin("patch", 17, 9, "pin-9");

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static DSLContext dsl;
  private static ScriptScheduleInstanceRepository repository;

  @BeforeAll
  static void migrate() {
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    Flyway.configure()
        .dataSource(source)
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize(),
            "classpath:db/migration/saga")
        .schemas("public")
        .defaultSchema("public")
        .table("flyway_schema_history_automation_scripting_service")
        .placeholders(Map.of("serviceSchema", "public"))
        .load()
        .migrate();
    dsl = DSL.using(source, SQLDialect.POSTGRES);
    repository = new ScriptScheduleInstanceRepository(dsl);
  }

  @Test
  void preservesEveryOriginRowAndExactFencesWithoutMovingTheWriter() {
    var displacedPatch = save("tenant", "origin", "z", "displaced", 16L, 9);
    save("other-tenant", "origin", "z", "patch", 17L, 9);
    var oldEpoch = save("tenant", "origin", "b", "patch", null, 8);
    save("tenant", "other-instance", "a", "patch", 17L, 9);
    var current = save("tenant", "origin", "a", "patch", 17L, 9);
    var foreignBase = save("tenant", "origin", "c", "patch", 18L, 9);
    var differentRequest = save("tenant", "origin", "d", "patch", 17L, 9, "other-pin-request");
    var before =
        dsl.selectFrom(SCRIPT_SCHEDULE_INSTANCES).orderBy(SCRIPT_SCHEDULE_INSTANCES.ID).fetch();

    var census = repository.readReplacementSourceScheduleCensus("tenant", "origin", PIN, 5);
    assertThat(census)
        .containsExactly(
            new ReplacementSourceSchedule(displacedPatch, false),
            new ReplacementSourceSchedule(oldEpoch, false),
            new ReplacementSourceSchedule(current, true),
            new ReplacementSourceSchedule(foreignBase, false),
            new ReplacementSourceSchedule(differentRequest, false));
    var row = census.get(2).row();
    assertThat(row.getPointerVersion()).isEqualTo("pointer-12");
    assertThat(row.getRuntimeRegionId()).isEqualTo("region-4");
    assertThat(row.getRuntimeRegionEpoch()).isEqualTo(10);
    assertThat(row.getRowVersion()).isEqualTo(23);
    assertThat(row.getNextDueTickId()).isEqualTo(111);
    assertThat(row.getNextDueAt()).isNull();
    assertThat(row.getLastObservedTickId()).isEqualTo(100);
    assertThat(row.getPluginActivationEpoch()).isEqualTo(41);
    assertThat(row.getLifecycleRevision()).isEqualTo(42);
    assertThat(repository.readReplacementSourceScheduleCensus("tenant", "missing", PIN, 4))
        .isEmpty();
    assertThat(
            dsl.selectFrom(SCRIPT_SCHEDULE_INSTANCES).orderBy(SCRIPT_SCHEDULE_INSTANCES.ID).fetch())
        .isEqualTo(before);
  }

  @Test
  void refusesOverflowAndUnknownExactBinding() {
    save("refusal", "origin", "current", "patch", 17L, 9);
    save("refusal", "origin", "unknown-base", "patch", null, 9);
    assertThatThrownBy(
            () -> repository.readReplacementSourceScheduleCensus("refusal", "origin", PIN, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("row bound");
    assertThatThrownBy(
            () -> repository.readReplacementSourceScheduleCensus("refusal", "origin", PIN, 2))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unknown durable pin binding");
    assertThatThrownBy(() -> repository.readReplacementSourceScheduleCensus(" ", "origin", PIN, 2))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private ScriptScheduleInstance save(
      String tenant, String instance, String definition, String patch, Long baseId, long epoch) {
    return save(tenant, instance, definition, patch, baseId, epoch, "pin-" + epoch);
  }

  private ScriptScheduleInstance save(
      String tenant,
      String instance,
      String definition,
      String patch,
      Long baseId,
      long epoch,
      String requestId) {
    var row = new ScriptScheduleInstance();
    row.setTenantId(tenant);
    row.setGameInstanceId(instance);
    row.setScriptPatchVersion(patch);
    row.setScriptPatchBaseVersionId(baseId);
    row.setScriptPinEpoch(epoch);
    row.setLastObservedControlPlaneRequestId(requestId);
    row.setScriptId("script");
    row.setPlayableStateScope("SHARED");
    row.setWorldSlug("world");
    row.setRealmSlug("realm");
    row.setPointerVersion("pointer-12");
    row.setPluginId("plugin");
    row.setPluginVersionId("plugin-version");
    row.setBindingId("binding");
    row.setPluginActivationEpoch(41);
    row.setLifecycleRevision(42);
    row.setEventType("TIMER");
    row.setScheduleDefinitionId(definition);
    row.setScheduleKind("INTERVAL");
    row.setCadenceValue(11);
    row.setCadenceUnit("TICK");
    row.setTargetScopeType("REGION");
    row.setTargetScopeId("region-4");
    row.setMaterializationStatus("ACTIVE");
    row.setNextDueTickId(111L);
    row.setRuntimeRegionId("region-4");
    row.setRuntimeRegionEpoch(10L);
    row.setLastObservedTickId(100L);
    row.setLastRuntimeProgressObservedAt(Instant.parse("2026-12-16T00:00:00Z"));
    row.setObservedRuntimeVersionId("runtime");
    row.setScheduleMetadataJson("{}");
    row.setScheduleSemanticsHash("hash");
    row.setRowVersion(23);
    return repository.save(row);
  }
}
