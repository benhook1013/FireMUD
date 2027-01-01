package net.firedevops.firemud.worldmanagement.tenant;

import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.migration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog.FreshDisposition;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Actual World/Saga migration and PostgreSQL receiving-owner proof. The held installation source,
 * workload/catalog/input facts and launch callbacks are explicitly controlled synthetic fixtures.
 * These cases establish no genuine protected installation delivery, materialization or admission.
 */
@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class WorldRuntimeInstallationRegistryPostgresIntegrationTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String NAMESPACE = "test";
  private static final String FIRST_WALK = "world_first_walk_installation_registration";
  // The World process named by the controlled synthetic first-walk observation.
  private static final WorldFirstWalkInstallationArtifact.Installation FIRST_WALK_WORLD =
      new WorldFirstWalkInstallationArtifact.Installation(
          new WorldFirstWalkInstallationArtifact.Scope(
              UUID.fromString("00000000-0000-0000-0000-00000000000c"),
              UUID.fromString("00000000-0000-0000-0000-00000000000d"),
              "controlled-generation"),
          UUID.fromString("00000000-0000-0000-0000-000000000071"),
          "registry/world-management-service@" + DIGEST,
          UUID.fromString("00000000-0000-0000-0000-0000000001f4"));
  private static final Class<? extends Throwable> REFUSED =
      WorldRuntimeInstallationRegistry.RegistryUnavailableException.class;
  private static final String HISTORY = "flyway_schema_history_world_management_service";

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void unavailableDefaultSourceRefusesBeforeAnyRegistrationSnapshotOrCallback() {
    try (Fixture f = fixture(null)) {
      var registry = new WorldRuntimeInstallationRegistry(f.dsl, f.manager, f.schema, NAMESPACE);
      AtomicInteger calls = new AtomicInteger();
      assertThatThrownBy(registry::register)
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class);
      assertThatThrownBy(() -> registry.withLaunchOwners(UUID.randomUUID(), calls::incrementAndGet))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class);
      assertThatThrownBy(registry::current)
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class);
      assertThat(calls.get()).isZero();
      assertThat(f.count("world_runtime_installation_registration")).isZero();
      assertThat(f.count("world_runtime_installation_current")).isZero();
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
      assertThat(f.count("world_instance")).isZero();
    }
  }

  @Test
  void exactRegistrationIndependentReadbackAndRetryRetainBytesAndXmin() {
    try (Fixture f = fixture(null)) {
      byte[] original = artifact();
      var source = new ControlledInstallationSource(original);
      var registry = f.registry(source);
      var registered = registry.register();
      var retained = f.retainedRows("world_runtime_installation_registration");
      var pointer = f.retainedRows("world_runtime_installation_current");
      var independent = f.registry(source).current();
      assertThat(registered.revision()).isPositive();
      assertThat(independent.revision()).isEqualTo(registered.revision());
      assertThat(independent.artifact().exactBytes()).isEqualTo(original);
      assertThat(independent.artifact().digest())
          .isEqualTo(WorldRuntimeFamilyCatalog.sha256(original));
      assertThat(
              f.dsl
                  .fetchSingle("SELECT artifact_bytes FROM world_runtime_installation_registration")
                  .get(0, byte[].class))
          .isEqualTo(original);
      assertThat(registry.register().revision()).isEqualTo(registered.revision());
      assertThat(f.retainedRows("world_runtime_installation_registration")).isEqualTo(retained);
      assertThat(f.retainedRows("world_runtime_installation_current")).isEqualTo(pointer);
      assertThat(f.count("world_runtime_installation_registration")).isEqualTo(1);
      assertThat(source.closed.get()).isEqualTo(2);
    }
  }

  @Test
  void concurrentExactRegistrationsConvergeWithoutRewritingTheRetainedRow() throws Exception {
    try (Fixture f = fixture(null);
        var workers = Executors.newFixedThreadPool(2)) {
      var source = new ControlledInstallationSource(artifact());
      var first = workers.submit(() -> f.registry(source).register());
      var second = workers.submit(() -> f.registry(source).register());
      var firstResult = first.get(30, TimeUnit.SECONDS);
      var secondResult = second.get(30, TimeUnit.SECONDS);
      assertThat(firstResult.revision()).isEqualTo(secondResult.revision());
      assertThat(firstResult.artifact().exactBytes())
          .isEqualTo(secondResult.artifact().exactBytes());
      assertThat(f.count("world_runtime_installation_registration")).isEqualTo(1);
      assertThat(f.count("world_runtime_installation_current")).isEqualTo(1);
    }
  }

  @Test
  void conflictingExactBytesUnderTheSameArtifactIdentityRefuseWithoutMutation() {
    try (Fixture f = fixture(null)) {
      byte[] original = artifact();
      var source = new ControlledInstallationSource(original);
      var registry = f.registry(source);
      registry.register();
      var registrations = f.retainedRows("world_runtime_installation_registration");
      var pointers = f.retainedRows("world_runtime_installation_current");
      ObjectNode changed = (ObjectNode) JSON.readTree(original);
      changed.put("generation", "changed-generation");
      source.replace(JSON.writeValueAsBytes(changed));
      assertThatThrownBy(registry::register)
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessageContaining("changed");
      assertThat(f.retainedRows("world_runtime_installation_registration"))
          .isEqualTo(registrations);
      assertThat(f.retainedRows("world_runtime_installation_current")).isEqualTo(pointers);
      assertThat(registry.current().artifact().exactBytes()).isEqualTo(original);
    }
  }

  @Test
  void fixturePlacementRequiresTheFrozenLaunchCleanupContract() {
    try (Fixture f = fixture(null)) {
      var source = new ControlledInstallationSource(artifact());
      var registry = f.registry(source);
      UUID earlierLaunch = UUID.randomUUID();
      UUID placementLaunch = UUID.randomUUID();
      registry.register();
      registry.withLaunchOwners(earlierLaunch, () -> true);
      assertThat(placementCleanupAuthorized(f, earlierLaunch, NAMESPACE)).isFalse();

      source.replace(placementCleanupArtifact(f));
      registry.register();
      registry.withLaunchOwners(placementLaunch, () -> true);
      assertThat(placementCleanupAuthorized(f, earlierLaunch, NAMESPACE)).isFalse();
      assertThat(placementCleanupAuthorized(f, placementLaunch, NAMESPACE)).isTrue();
      assertThat(placementCleanupAuthorized(f, placementLaunch, "other-namespace")).isFalse();
      assertThat(placementCleanupAuthorized(f, UUID.randomUUID(), NAMESPACE)).isFalse();

      source.replace(artifact());
      registry.register();
      assertThat(placementCleanupAuthorized(f, earlierLaunch, NAMESPACE)).isFalse();
      assertThat(placementCleanupAuthorized(f, placementLaunch, NAMESPACE)).isTrue();
    }
  }

  @Test
  void fixturePlacementRejectsEachIndividualCleanupContractMismatch() {
    try (Fixture f = fixture(null)) {
      var source = new ControlledInstallationSource(placementCleanupArtifact(f));
      var registry = f.registry(source);
      UUID validLaunch = UUID.randomUUID();
      registry.register();
      registry.withLaunchOwners(validLaunch, () -> true);
      assertThat(placementCleanupAuthorized(f, validLaunch, NAMESPACE)).isTrue();

      // Every negative artifact starts with the same valid six-family shape, independently
      // changing one required property. Each generated artifact has its own registration ID.
      for (int familyIndex = 0; familyIndex < 6; familyIndex++) {
        for (String field :
            List.of(
                "missing-family", "operation", "requestIdentity", "acknowledgement", "retention")) {
          var changed = (ObjectNode) JSON.readTree(placementCleanupArtifact(f));
          var world = (ObjectNode) changed.path("members").get(2);
          var families = (ArrayNode) world.path("families");
          var family = (ObjectNode) families.get(familyIndex);
          String familyId = family.path("familyId").asText();
          if ("missing-family".equals(field)) {
            families.remove(familyIndex);
          } else {
            var cleanup = (ObjectNode) family.path("cleanupContract");
            cleanup.put(field, "different-contract/v1");
          }
          source.replace(JSON.writeValueAsBytes(changed));
          UUID rejectedLaunch = UUID.randomUUID();
          registry.register();
          registry.withLaunchOwners(rejectedLaunch, () -> true);
          assertThat(placementCleanupAuthorized(f, rejectedLaunch, NAMESPACE))
              .as("%s/%s", familyId, field)
              .isFalse();
          assertThat(placementCleanupAuthorized(f, validLaunch, NAMESPACE)).isTrue();
        }
      }
    }
  }

  private static boolean placementCleanupAuthorized(
      Fixture fixture, UUID instance, String namespace) {
    return fixture
        .dsl
        .fetchSingle(
            "SELECT world_fixture_placement_cleanup_launch_authorized(?::uuid, ?::varchar)",
            instance,
            namespace)
        .get(0, Boolean.class);
  }

  private static byte[] placementCleanupArtifact(Fixture fixture) {
    var catalog =
        fixture.dsl.fetchSingle(
            "SELECT catalog_epoch,catalog_digest FROM world_runtime_family_catalog_epoch "
                + "ORDER BY catalog_epoch DESC LIMIT 1");
    byte[] original = artifact();
    var installation = (ObjectNode) JSON.readTree(original);
    var members = (ArrayNode) installation.path("members");
    var world = (ObjectNode) members.remove(1);
    world.put("workloadName", "world-management-service");
    world.put("containerName", "world-management-service");
    members.add(world);
    var source = (ObjectNode) world.path("catalogSources").get(0);
    source.put("contract", "world-runtime-family-catalog/v1");
    source.put("epoch", catalog.get("catalog_epoch", Long.class).toString());
    source.put("digest", catalog.get("catalog_digest", String.class));
    var families = world.putArray("families");
    for (String name :
        List.of(
            "character_location",
            "region_instance",
            "room_instance",
            "room_instance_exit",
            "world_instance",
            "zone_instance")) {
      var family = families.addObject();
      family.put("familyId", name);
      family.put("catalogSourceId", source.path("sourceId").asText());
      family.put("replacementClass", "S3");
      var cleanup = family.putObject("cleanupContract");
      cleanup.put("operation", "world-cleanup-run-owned-fixed-preset/v2");
      cleanup.put("requestIdentity", "world-runtime-termination-snapshot/v1");
      cleanup.put("acknowledgement", "world-run-owned-fixed-preset-cleanup-ack/v2");
      cleanup.put("retention", "world-run-owned-fixed-preset-retain-fenced-placement/v2");
    }
    return JSON.writeValueAsBytes(installation);
  }

  @Test
  void frozenOwnersAreCompleteAndNewInstallationInvalidatesOldFreezeWithoutResampling() {
    try (Fixture f = fixture(null)) {
      var source = new ControlledInstallationSource(artifact());
      var registry = f.registry(source);
      var first = registry.register();
      UUID gameInstanceId = UUID.randomUUID();
      AtomicInteger calls = new AtomicInteger();
      registry.preflightLaunchOwners(gameInstanceId);
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
      assertThat(registry.withLaunchOwners(gameInstanceId, calls::incrementAndGet)).isEqualTo(1);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT jsonb_array_length(required_owners) FROM world_runtime_required_owner_snapshot")
                  .get(0, Integer.class))
          .isEqualTo(2);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT required_owners=world_runtime_required_owners(?) FROM world_runtime_required_owner_snapshot",
                      first.artifact().exactBytes())
                  .get(0, Boolean.class))
          .isTrue();
      var frozen = f.retainedRows("world_runtime_required_owner_snapshot");
      registry.preflightLaunchOwners(gameInstanceId);
      assertThat(f.retainedRows("world_runtime_required_owner_snapshot")).isEqualTo(frozen);
      assertThat(registry.withLaunchOwners(gameInstanceId, calls::incrementAndGet)).isEqualTo(2);
      assertThat(f.retainedRows("world_runtime_required_owner_snapshot")).isEqualTo(frozen);

      source.replace(artifact());
      var second = registry.register();
      assertThat(second.revision()).isGreaterThan(first.revision());
      assertThatThrownBy(() -> registry.preflightLaunchOwners(gameInstanceId))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessageContaining("Frozen required-owner set is absent or invalidated");
      assertThat(f.retainedRows("world_runtime_required_owner_snapshot")).isEqualTo(frozen);
      assertThatThrownBy(() -> registry.withLaunchOwners(gameInstanceId, calls::incrementAndGet))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class);
      assertThat(calls.get()).isEqualTo(2);
      assertThat(f.retainedRows("world_runtime_required_owner_snapshot")).isEqualTo(frozen);
      assertThat(registry.withLaunchOwners(UUID.randomUUID(), calls::incrementAndGet)).isEqualTo(3);
      assertThat(f.count("world_runtime_required_owner_snapshot")).isEqualTo(2);
      assertThat(f.count("world_instance")).isZero();
    }
  }

  @Test
  void missingCatalogAndUnresolvedClassificationPreventSnapshotAndCallback() {
    try (Fixture f = fixture(null)) {
      ObjectNode unresolved = (ObjectNode) JSON.readTree(artifact());
      ((ObjectNode) unresolved.get("members").get(0).get("families").get(0))
          .put("replacementClass", "UNRESOLVED");
      var source = new ControlledInstallationSource(JSON.writeValueAsBytes(unresolved));
      var registry = f.registry(source);
      registry.register();
      AtomicInteger calls = new AtomicInteger();
      assertThatThrownBy(() -> registry.withLaunchOwners(UUID.randomUUID(), calls::incrementAndGet))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessage("Protected installation owner set is unresolved");
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
      assertThat(calls.get()).isZero();

      ObjectNode missing = (ObjectNode) JSON.readTree(artifact());
      ((ObjectNode) missing.get("members").get(0)).putArray("catalogSources");
      source.replace(JSON.writeValueAsBytes(missing));
      assertThatThrownBy(registry::register)
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessage("Protected installation evidence is invalid");
      assertThatThrownBy(() -> registry.withLaunchOwners(UUID.randomUUID(), calls::incrementAndGet))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessage("Protected installation evidence is invalid");
      assertThat(f.count("world_runtime_installation_registration")).isEqualTo(1);
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
      assertThat(calls.get()).isZero();
    }
  }

  @Test
  void heldSourceChangingInsideRegistrationRollsBackRowsAndCurrentPointer() {
    try (Fixture f = fixture(null)) {
      var source = new ControlledInstallationSource(artifact());
      source.changeOnCheck = 2;
      source.replacement = artifact();
      assertThatThrownBy(() -> f.registry(source).register())
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class);
      assertThat(f.count("world_runtime_installation_registration")).isZero();
      assertThat(f.count("world_runtime_installation_current")).isZero();
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
      assertThat(source.closed.get()).isEqualTo(1);
    }
  }

  @Test
  void directSqlCannotFreezeACallerSelectedSubsetOrForeignRevision() {
    try (Fixture f = fixture(null)) {
      var registration = f.registry(new ControlledInstallationSource(artifact())).register();
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO world_runtime_required_owner_snapshot"
                      + "(canonical_game_instance_id,target_namespace,registry_revision,artifact_digest,required_owners)"
                      + " SELECT ?,target_namespace,revision,artifact_digest,"
                      + " jsonb_build_array(world_runtime_required_owners(artifact_bytes)->0)"
                      + " FROM world_runtime_installation_registration WHERE revision=?",
                  UUID.randomUUID(),
                  registration.revision()))
          .hasMessageContaining("complete current installation");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO world_runtime_required_owner_snapshot"
                      + "(canonical_game_instance_id,target_namespace,registry_revision,artifact_digest,required_owners)"
                      + " VALUES (?,?,?,?,world_runtime_required_owners(?))",
                  UUID.randomUUID(),
                  NAMESPACE,
                  registration.revision() + 1,
                  registration.artifact().digest(),
                  registration.artifact().exactBytes()))
          .hasMessageContaining("Frozen owners must match the complete current installation")
          .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("23514"));
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
    }
  }

  @Test
  void immutableRegistrationAndFrozenHistoryRejectUpdatesDeletesAndTruncate() {
    try (Fixture f = fixture(null)) {
      var registry = f.registry(new ControlledInstallationSource(artifact()));
      registry.register();
      registry.withLaunchOwners(UUID.randomUUID(), () -> "controlled callback");
      for (String table :
          List.of(
              "world_runtime_installation_registration", "world_runtime_required_owner_snapshot")) {
        var retained = f.retainedRows(table);
        boolean registration = table.equals("world_runtime_installation_registration");
        assertEnabledBeforeTruncateTrigger(
            f.dsl,
            table,
            registration
                ? "world_runtime_installation_no_truncate"
                : "world_runtime_required_owners_no_truncate");
        String column = registration ? "artifact_digest" : "required_owners";
        // Ask PostgreSQL to reach the immutability trigger on either FK-referenced table.
        String truncate = "TRUNCATE " + table + " CASCADE";
        for (String statement :
            List.of(
                "UPDATE " + table + " SET " + column + "=" + column,
                "DELETE FROM " + table,
                truncate)) {
          assertThatThrownBy(() -> f.dsl.execute(statement))
              .hasMessageContaining("Runtime installation and required-owner history is immutable")
              .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("55000"));
          assertThat(f.retainedRows(table)).isEqualTo(retained);
        }
      }
    }
  }

  @Test
  void currentPointerOnlyAdvancesAndHistoricalRegistrationCannotBeReinstalled() {
    try (Fixture f = fixture(null)) {
      byte[] firstBytes = artifact();
      var source = new ControlledInstallationSource(firstBytes);
      var registry = f.registry(source);
      var first = registry.register();
      source.replace(artifact());
      var second = registry.register();
      var pointer = f.retainedRows("world_runtime_installation_current");
      for (long revision : List.of(first.revision(), second.revision())) {
        assertThatThrownBy(() ->
                f.dsl.execute(
                    "UPDATE world_runtime_installation_current SET revision=?,artifact_digest=? WHERE target_namespace=?",
                    revision,
                    revision == first.revision()
                        ? first.artifact().digest()
                        : second.artifact().digest(),
                    NAMESPACE))
            .hasMessageContaining("monotonically");
      }
      for (String statement :
          List.of(
              "DELETE FROM world_runtime_installation_current",
              "TRUNCATE world_runtime_installation_current")) {
        assertThatThrownBy(() -> f.dsl.execute(statement))
            .hasMessageContaining("Current runtime installation cannot be deleted")
            .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("55000"));
      }
      source.replace(firstBytes);
      assertThatThrownBy(registry::register)
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasMessageContaining("Historical");
      assertThat(f.retainedRows("world_runtime_installation_current")).isEqualTo(pointer);
      assertThat(f.count("world_runtime_installation_registration")).isEqualTo(2);
      assertThat(registry.current().revision()).isEqualTo(second.revision());
    }
  }

  @Test
  void installedLaunchPredicateRequiresTheExactCurrentFreezeOnControlledReceiverOnly() {
    try (Fixture f = fixture(null)) {
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid"
                          + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                          + " WHERE n.nspname=? AND c.relname='world_instance'"
                          + " AND t.tgname='world_instance_registered_launch_owners' AND NOT t.tgisinternal",
                      f.schema)
                  .get(0, Long.class))
          .isEqualTo(1);
      String receiver = f.createLaunchReceiver();
      var source = new ControlledInstallationSource(artifact());
      var registry = f.registry(source);
      registry.register();
      UUID instanceId = UUID.randomUUID();
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')", instanceId, NAMESPACE))
          .hasMessageContaining("complete current frozen runtime owners");
      registry.withLaunchOwners(
          instanceId,
          () ->
              f.dsl.execute(
                  "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')", instanceId, NAMESPACE));
      source.replace(artifact());
      registry.register();
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE " + receiver + " SET status='ACTIVE' WHERE canonical_game_instance_id=?",
                  instanceId))
          .hasMessageContaining("complete current frozen runtime owners");
      assertThat(f.dsl.fetchSingle("SELECT status FROM " + receiver).get(0, String.class))
          .isEqualTo("PREPARING");
      assertThat(f.count("world_instance")).isZero();
      assertThat(f.count("world_canonical_instance_preparation")).isZero();
      assertThat(f.count("character_location")).isZero();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void holderDisconnectRetainsInstallationUntilSynchronousLaunchTransactionEnds(boolean commit) {
    try (Fixture f = fixture(null)) {
      String receiver = f.createLaunchReceiver();
      var source = new ControlledInstallationSource(artifact());
      var registry = f.registry(source);
      var initial = registry.register();
      byte[] replacement = artifact();
      UUID instanceId = UUID.randomUUID();
      var abort = new IllegalStateException("Controlled launch abort");
      var completion = new AtomicReference<Integer>();
      // This data source opens a separate connection, even inside the launch transaction.
      var observer = DSL.using(f.source, SQLDialect.POSTGRES);
      String count = "SELECT count(*) FROM " + receiver;
      source.beforeRelease =
          () -> {
            assertThat(completion.get())
                .isEqualTo(
                    commit
                        ? TransactionSynchronization.STATUS_COMMITTED
                        : TransactionSynchronization.STATUS_ROLLED_BACK);
            assertThat(observer.fetchSingle(count).get(0, Long.class)).isEqualTo(commit ? 1L : 0L);
            assertThat(source.tryReplace(replacement)).isFalse();
          };

      var transaction = new TransactionTemplate(f.manager);
      Supplier<Integer> launchOwner =
          () ->
              transaction.execute(status -> {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCompletion(int status) {
                        completion.set(status);
                      }
                    });
                assertThat(
                        f.dsl.execute(
                            "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')",
                            instanceId,
                            NAMESPACE))
                    .isEqualTo(1);
                source.disconnectTransport();
                assertThatThrownBy(source::acquireCurrent)
                    .isInstanceOf(
                        WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
                    .hasMessageContaining("transport");
                assertThat(completion.get()).isNull();
                assertThat(observer.fetchSingle(count).get(0, Long.class)).isZero();
                assertThat(source.tryReplace(replacement)).isFalse();
                if (!commit) throw abort;
                return 1;
              });
      if (commit) {
        assertThat(registry.withLaunchOwners(instanceId, launchOwner)).isEqualTo(1);
      } else {
        assertThatThrownBy(() -> registry.withLaunchOwners(instanceId, launchOwner))
            .isSameAs(abort)
            .satisfies(failure -> assertThat(failure.getSuppressed()).isEmpty());
      }
      assertThat(source.closed.get()).isEqualTo(2);
      assertThat(source.tryReplace(replacement)).isTrue();
      source.reconnectTransport();
      source.beforeRelease = () -> {};
      var next = registry.register();
      assertThat(next.revision()).isGreaterThan(initial.revision());
      assertThat(next.artifact().exactBytes()).isEqualTo(replacement);
    }
  }

  @Test
  void terminationLedgerSealsItsTablesAndPreservesExistingWorldCatalogHistory() {
    try (Fixture f = fixture("1070")) {
      var catalog = new WorldRuntimeFamilyCatalogRepository(f.dsl, f.manager, f.schema, NAMESPACE);
      var historical = catalog.read(new Request(UUID.randomUUID(), NAMESPACE));
      var retainedEpochs = f.retainedRows("world_runtime_family_catalog_epoch");
      var retainedSnapshots = f.retainedRows("world_runtime_family_catalog_snapshot");
      var retainedHistory = f.retainedRows(HISTORY);

      assertThat(historical.catalog().catalogEpoch()).isEqualTo(6);
      var ledgerMigration = migration(f.source, f.schema, "1070.1");
      ledgerMigration.migrate();
      assertThat(ledgerMigration.info().current().getVersion().getVersion()).isEqualTo("1070.1");
      var ledger = catalog.read(new Request(UUID.randomUUID(), NAMESPACE)).catalog();
      assertThat(ledger.catalogEpoch()).isEqualTo(historical.catalog().catalogEpoch() + 1);
      assertThat(ledger.families())
          .extracting(WorldRuntimeFamilyCatalog.Family::familyId)
          .contains(
              "world_runtime_termination_owner_snapshot", "world_runtime_termination_owner_ack");
      assertThat(f.retainedRows("world_runtime_family_catalog_epoch")).containsAll(retainedEpochs);
      var ledgerEpochs = f.retainedRows("world_runtime_family_catalog_epoch");

      var replayMigration = migration(f.source, f.schema, "1070.2");
      replayMigration.migrate();
      assertThat(replayMigration.info().current().getVersion().getVersion()).isEqualTo("1070.2");
      var current = catalog.read(new Request(UUID.randomUUID(), NAMESPACE)).catalog();
      assertThat(current.catalogEpoch()).isEqualTo(ledger.catalogEpoch() + 1);
      assertThat(current.catalogEpoch()).isEqualTo(8);
      assertThat(f.retainedRows("world_runtime_family_catalog_epoch")).containsAll(ledgerEpochs);
      assertThat(f.retainedRows("world_runtime_family_catalog_snapshot"))
          .containsAll(retainedSnapshots);
      assertThat(f.retainedRows(HISTORY)).containsAll(retainedHistory);
      assertThatThrownBy(() -> catalog.readExact(historical.request()))
          .isInstanceOf(WorldRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      for (String ledgerFamily :
          List.of(
              "world_runtime_termination_owner_snapshot", "world_runtime_termination_owner_ack")) {
        assertThat(current.families())
            .filteredOn(family -> family.familyId().equals(ledgerFamily))
            .extracting(WorldRuntimeFamilyCatalog.Family::freshDisposition)
            .containsExactly(FreshDisposition.PROVENANCE_ONLY);
      }
      assertThat(
              f.dsl
                  .fetchSingle(
                      """
                      SELECT count(*) FROM pg_trigger
                      WHERE tgrelid='world_instance'::regclass
                          AND tgname='world_runtime_capture_termination_owners'
                          AND tgenabled='O'
                      """)
                  .get(0, Long.class))
          .isEqualTo(1);
    }
  }

  @Test
  void terminationLedgerFreezesExactOwnersAndRetainsAcknowledgementAcrossPointerAdvance() {
    try (Fixture f = fixture(null)) {
      var source = new ControlledInstallationSource(artifact());
      var registry = f.registry(source);
      var original = registry.register();
      UUID instance = UUID.randomUUID();
      UUID tenant = UUID.randomUUID();
      UUID playable = UUID.randomUUID();
      String request = UUID.randomUUID().toString();
      String probe = f.probeSchema();
      var db = f.installTerminationProbe();
      db.execute(
          "INSERT INTO world_instance VALUES (?,?,?,?,'SHARED','ACTIVE',1,NULL)",
          instance,
          NAMESPACE,
          tenant,
          playable);
      String terminate =
          """
          UPDATE world_instance SET status='TERMINATING', lifecycle_epoch=?, termination_request_id=?
          WHERE canonical_game_instance_id=?
          """;
      db.execute(
          "INSERT INTO world_instance VALUES (NULL,?,?,?,'SHARED','ACTIVE',1,NULL)",
          NAMESPACE,
          tenant,
          playable);
      assertThat(
              db.execute(
                  "UPDATE world_instance SET status='TERMINATING' WHERE canonical_game_instance_id IS NULL"))
          .isEqualTo(1);
      assertThat(retainedRows(db, "world_runtime_termination_owner_snapshot")).isEmpty();
      assertThatThrownBy(() -> db.execute(terminate, 2L, request, instance))
          .hasMessageContaining("Canonical termination requires frozen launch owners");
      for (String invalidRequest : List.of("", " ", "\t", "\u2003")) {
        assertThatThrownBy(() -> db.execute(terminate, 2L, invalidRequest, instance))
            .hasMessageContaining("positive lifecycle epoch and stable request");
      }
      assertThatThrownBy(() -> db.execute(terminate, 2L, null, instance))
          .hasMessageContaining("positive lifecycle epoch and stable request");
      assertThatThrownBy(() -> db.execute(terminate, 0L, request, instance))
          .hasMessageContaining("positive lifecycle epoch and stable request");
      // The real protected registration owns this freeze. The probe copies it
      // alongside a controlled lifecycle receiver because the existing adapters prohibit
      // canonical termination. The new ledger's actual trigger/functions and FKs stay active.
      registry.withLaunchOwners(instance, () -> "controlled launch");
      db.execute(
          "INSERT INTO world_runtime_required_owner_snapshot SELECT * FROM "
              + f.schema
              + ".world_runtime_required_owner_snapshot");

      assertThatThrownBy(() ->
              db.execute(
                  """
                  INSERT INTO world_runtime_termination_owner_snapshot
                      (canonical_game_instance_id,target_namespace,canonical_tenant_id,
                      playable_state_namespace_id,playable_state_scope,lifecycle_epoch,termination_request_id,
                      registry_revision,artifact_digest,required_owners)
                  SELECT canonical_game_instance_id,target_namespace,?,?,'SHARED',2,?,registry_revision,
                      artifact_digest,required_owners
                  FROM world_runtime_required_owner_snapshot
                  """,
                  tenant,
                  playable,
                  request))
          .hasMessageContaining("exact lifecycle request and frozen launch owners");

      // Change the current installation before termination, and remove one of the original
      // required owners. The old launch's exact set remains authoritative for both receipts.
      var changed = (ObjectNode) JSON.readTree(artifact());
      ((ArrayNode) changed.get("members")).remove(0);
      source.replace(JSON.writeValueAsBytes(changed));
      assertThat(registry.register().revision()).isGreaterThan(original.revision());

      assertThatThrownBy(() ->
              db.transaction(tx -> {
                var local = DSL.using(tx);
                local.execute(terminate, 2L, request, instance);
                assertThat(retainedRows(local, "world_runtime_termination_owner_snapshot"))
                    .hasSize(1);
                throw new IllegalStateException("controlled lifecycle rollback");
              }))
          .hasMessageContaining("controlled lifecycle rollback");
      assertThat(retainedRows(db, "world_runtime_termination_owner_snapshot")).isEmpty();
      db.execute(terminate, 2L, request, instance);
      var snapshot = db.fetchSingle("SELECT * FROM world_runtime_termination_owner_snapshot");
      assertThat(snapshot.get("playable_state_scope", String.class)).isEqualTo("SHARED");
      assertThat(snapshot.get("registry_revision", Long.class)).isEqualTo(original.revision());
      assertThat(snapshot.get("artifact_digest", String.class))
          .isEqualTo(original.artifact().digest());
      assertThat(
              db.fetchSingle(
                      """
                      SELECT s.required_owners=f.required_owners AND jsonb_array_length(s.required_owners)=2
                      FROM world_runtime_termination_owner_snapshot s
                      JOIN world_runtime_required_owner_snapshot f USING (canonical_game_instance_id)
                      """)
                  .get(0, Boolean.class))
          .isTrue();
      assertThatThrownBy(() ->
              db.execute(
                  """
                  INSERT INTO world_runtime_termination_owner_snapshot
                      (canonical_game_instance_id,target_namespace,canonical_tenant_id,
                      playable_state_namespace_id,playable_state_scope,lifecycle_epoch,termination_request_id,
                      registry_revision,artifact_digest,required_owners)
                  SELECT canonical_game_instance_id,target_namespace,canonical_tenant_id,
                      playable_state_namespace_id,playable_state_scope,lifecycle_epoch,termination_request_id,
                      registry_revision,artifact_digest,jsonb_build_array(required_owners->0)
                  FROM world_runtime_termination_owner_snapshot
                  """))
          .hasMessageContaining("exact lifecycle request and frozen launch owners");

      String recordAck =
          "SELECT * FROM "
              + probe
              + ".world_runtime_record_termination_owner_ack(?,?,?,?,?,?,?,?,?,?,?,?)";
      byte[] originalEvidence = " { \"original\" : true }\n".getBytes(StandardCharsets.UTF_8);
      String evidenceDigest = WorldRuntimeFamilyCatalog.sha256(originalEvidence);
      Object[] acknowledgement = {
        instance,
        NAMESPACE,
        tenant,
        playable,
        "SHARED",
        2L,
        request,
        original.revision(),
        original.artifact().digest(),
        "entity-management-service",
        originalEvidence,
        evidenceDigest
      };
      var receipt = db.fetchSingle(recordAck, acknowledgement);
      assertThat(receipt.get("playable_state_scope", String.class)).isEqualTo("SHARED");
      assertThat(receipt.get("evidence_bytes", byte[].class)).isEqualTo(originalEvidence);
      var retained = retainedRows(db, "world_runtime_termination_owner_ack");
      var retainedSnapshot = retainedRows(db, "world_runtime_termination_owner_snapshot");

      source.replace(artifact());
      assertThat(registry.register().revision()).isGreaterThan(original.revision() + 1);
      assertThat(db.fetchSingle(recordAck, acknowledgement).get("evidence_digest", String.class))
          .isEqualTo(evidenceDigest);
      assertThat(retainedRows(db, "world_runtime_termination_owner_ack")).isEqualTo(retained);
      Object[] conflictingValues = {
        UUID.randomUUID(),
        "foreign",
        UUID.randomUUID(),
        UUID.randomUUID(),
        "ISOLATED",
        3L,
        UUID.randomUUID().toString(),
        original.revision() + 1,
        DIGEST,
        "foreign-sidecar"
      };
      for (int i = 0; i < conflictingValues.length; i++) {
        Object[] different = acknowledgement.clone();
        different[i] = conflictingValues[i];
        assertThatThrownBy(() -> db.fetchSingle(recordAck, different))
            .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("23514"));
      }
      Object[] different = acknowledgement.clone();
      different[10] = "{\"original\":true}".getBytes(StandardCharsets.UTF_8);
      different[11] = WorldRuntimeFamilyCatalog.sha256((byte[]) different[10]);
      assertThatThrownBy(() -> db.fetchSingle(recordAck, different))
          .hasMessageContaining("conflicts with retained exact identity or evidence");
      Object[] badDigest = acknowledgement.clone();
      badDigest[11] = DIGEST;
      assertThatThrownBy(() -> db.fetchSingle(recordAck, badDigest))
          .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("23514"));

      for (String table :
          List.of(
              "world_runtime_termination_owner_snapshot", "world_runtime_termination_owner_ack")) {
        String trigger =
            table.endsWith("_snapshot")
                ? "world_runtime_termination_snapshot_no_truncate"
                : "world_runtime_termination_ack_no_truncate";
        assertEnabledBeforeTruncateTrigger(f.dsl, table, trigger);
        assertEnabledBeforeTruncateTrigger(db, table, trigger);
        for (String statement :
            List.of(
                "UPDATE " + table + " SET termination_request_id=" + "termination_request_id",
                "DELETE FROM " + table,
                "TRUNCATE " + table + " CASCADE")) {
          assertThatThrownBy(() -> db.execute(statement))
              .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("55000"));
        }
      }
      assertThat(retainedRows(db, "world_runtime_termination_owner_ack")).isEqualTo(retained);
      assertThat(retainedRows(db, "world_runtime_termination_owner_snapshot"))
          .isEqualTo(retainedSnapshot);

      Object[] firstWorldAck = acknowledgement.clone();
      firstWorldAck[9] = "world-management-service";
      String[] foreignKeyFields = {
        "target namespace",
        "tenant",
        "playable namespace",
        "scope",
        "epoch",
        "termination request",
        "registry revision",
        "artifact digest"
      };
      int[] foreignKeyIndices = {1, 2, 3, 4, 5, 6, 7, 8};
      for (int i = 0; i < foreignKeyFields.length; i++) {
        var field = foreignKeyFields[i];
        int index = foreignKeyIndices[i];
        Object[] mismatched = firstWorldAck.clone();
        mismatched[index] = conflictingValues[index];
        assertThatThrownBy(() -> db.fetchSingle(recordAck, mismatched))
            .satisfies(failure -> assertThat(sqlState(failure)).as(field).isEqualTo("23503"));
        assertThat(retainedRows(db, "world_runtime_termination_owner_ack"))
            .as(field)
            .isEqualTo(retained);
      }

      Object[] firstWorldBadDigest = firstWorldAck.clone();
      firstWorldBadDigest[11] = DIGEST;
      assertThatThrownBy(() -> db.fetchSingle(recordAck, firstWorldBadDigest))
          .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("23514"));
      assertThat(retainedRows(db, "world_runtime_termination_owner_ack")).isEqualTo(retained);
      var worldReceipt = db.fetchSingle(recordAck, firstWorldAck);
      assertThat(worldReceipt.get("evidence_digest", String.class)).isEqualTo(evidenceDigest);
      assertThat(retainedRows(db, "world_runtime_termination_owner_ack"))
          .hasSize(retained.size() + 1);
    }
  }

  @Test
  void forward1048Preserves1047EpochsSnapshotsAndHistoryAndSealsEpochThree() {
    try (Fixture f = fixture("1047")) {
      var catalogOwner =
          new WorldRuntimeFamilyCatalogRepository(f.dsl, f.manager, f.schema, NAMESPACE);
      Request oldRequest = new Request(UUID.randomUUID(), NAMESPACE);
      var oldSnapshot = catalogOwner.read(oldRequest);
      assertThat(oldSnapshot.catalog().catalogEpoch()).isEqualTo(2);
      var epochs = f.retainedRows("world_runtime_family_catalog_epoch");
      var snapshots = f.retainedRows("world_runtime_family_catalog_snapshot");
      var history = f.retainedRows(HISTORY);
      assertThat(f.count("saga_instance")).isZero();

      migration(f.source, f.schema, "1048").migrate();
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(t)::text||':'||xmin::text AS value"
                          + " FROM world_runtime_family_catalog_epoch t WHERE catalog_epoch<=2 ORDER BY value")
                  .getValues(0, String.class))
          .isEqualTo(epochs);
      assertThat(f.retainedRows("world_runtime_family_catalog_snapshot")).isEqualTo(snapshots);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(t)::text||':'||xmin::text AS value FROM "
                          + HISTORY
                          + " t WHERE version IS DISTINCT FROM '1048' ORDER BY value")
                  .getValues(0, String.class))
          .isEqualTo(history);
      assertThat(f.count("world_runtime_family_catalog_epoch")).isEqualTo(3);
      assertThatThrownBy(() -> catalogOwner.readExact(oldRequest))
          .isInstanceOf(WorldRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = catalogOwner.read(new Request(UUID.randomUUID(), NAMESPACE)).catalog();
      assertThat(current.catalogEpoch()).isEqualTo(3);
      assertThat(current.families())
          .anyMatch(family -> family.familyId().equals("world_runtime_installation_registration"));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=world_runtime_family_catalog_bytes(catalog_epoch)"
                          + " FROM world_runtime_family_catalog_epoch WHERE catalog_epoch=3")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.count("world_runtime_installation_registration")).isZero();
      migration(f.source, f.schema, "1048").validate();
    }
  }

  @Test
  void firstWalkRegistrationIsRevokedBeforeAChangeAndOnlyANewerOneRestoresIt() {
    try (Fixture f = fixture(null)) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      byte[] original = firstWalkArtifact(root -> {});
      byte[] newer =
          firstWalkArtifact(root -> root.put("artifactId", UUID.randomUUID().toString()));
      assertThat(registry.readLatest()).isEmpty();
      assertThatThrownBy(registry::current).isInstanceOf(REFUSED);

      var first = registry.register(original);
      var rows = f.retainedRows(FIRST_WALK);
      assertThat(registry.register(original).revision()).isEqualTo(first.revision());
      assertThat(f.retainedRows(FIRST_WALK)).isEqualTo(rows);
      assertThat(registry.current().artifact().exactBytes()).isEqualTo(original);
      assertThatThrownBy(() -> registry.register(newer))
          .isInstanceOf(REFUSED)
          .hasMessageContaining("revoked before a change");

      UUID instance = UUID.randomUUID();
      String receiver = f.createLaunchReceiver();
      String insert = "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')";
      String activate =
          "UPDATE " + receiver + " SET status='ACTIVE' WHERE canonical_game_instance_id=?";
      assertThatThrownBy(() -> f.dsl.execute(insert, instance, "playable-dev"))
          .hasMessageContaining("complete current frozen runtime owners");
      assertThatThrownBy(() ->
              registry.withFirstWalkLaunch(
                  instance, () -> f.dsl.execute(insert, instance, NAMESPACE)))
          .hasMessageContaining("requires its current registration");
      registry.withFirstWalkLaunch(instance, () -> f.dsl.execute(insert, instance, "playable-dev"));

      assertThatThrownBy(() -> registry.revoke(first.revision() + 1, first.identity().digest()))
          .isInstanceOf(REFUSED);
      var revoked = registry.revoke(first.revision(), first.identity().digest());
      assertThat(revoked.revoked()).isTrue();
      rows = f.retainedRows(FIRST_WALK);
      registry.revoke(first.revision(), first.identity().digest());
      assertThat(f.retainedRows(FIRST_WALK)).isEqualTo(rows);

      var calls = new AtomicInteger();
      assertThatThrownBy(() -> registry.withFirstWalkLaunch(instance, calls::incrementAndGet))
          .isInstanceOf(REFUSED);
      assertThatThrownBy(() -> registry.preflightFirstWalkLaunch(instance)).isInstanceOf(REFUSED);
      assertThatThrownBy(() -> f.dsl.execute(activate, instance))
          .hasMessageContaining("requires its current registration");
      assertThatThrownBy(() -> f.lockFirstWalk(registry, instance)).isInstanceOf(REFUSED);
      assertThatThrownBy(() -> registry.register(original)).isInstanceOf(REFUSED);
      assertThat(calls.get()).isZero();
      // History stays readable after revocation.
      assertThat(registry.read(first.identity().digest()).orElseThrow().artifact().exactBytes())
          .isEqualTo(original);

      var second = registry.register(newer);
      assertThat(second.revision()).isGreaterThan(first.revision());
      assertThat(f.lockFirstWalk(registry, instance)).isEqualTo(second.identity());
      assertThat(registry.withFirstWalkLaunch(instance, () -> f.dsl.execute(activate, instance)))
          .isEqualTo(1);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT registration_revision FROM world_first_walk_instance_snapshot")
                  .get(0, Long.class))
          .isEqualTo(first.revision());

      registry.revoke(second.revision(), second.identity().digest());
      registry.register(
          firstWalkArtifact(root -> {
            root.put("artifactId", UUID.randomUUID().toString());
            root.put("installationId", UUID.randomUUID().toString());
          }));
      assertThatThrownBy(() -> f.lockFirstWalk(registry, instance))
          .as("another installation never adopts an earlier instance")
          .isInstanceOf(REFUSED);
      assertThatThrownBy(() -> registry.preflightFirstWalkLaunch(instance))
          .as("refused before the launch takes any Account protection")
          .isInstanceOf(REFUSED);
      registry.preflightFirstWalkLaunch(UUID.randomUUID());
    }
  }

  @Test
  void firstWalkRegistrationServesOnlyItsOwnWorldProcessAndNamespace() {
    try (Fixture f = fixture(null)) {
      var own = FIRST_WALK_WORLD;
      var restarted =
          f.firstWalk(
              new WorldFirstWalkInstallationArtifact.Installation(
                  own.scope(), own.worldDeploymentUid(), own.worldImage(), UUID.randomUUID()));
      byte[] bytes = firstWalkArtifact(root -> {});
      assertThatThrownBy(() -> restarted.register(bytes)).isInstanceOf(REFUSED);
      assertThat(f.count(FIRST_WALK)).isZero();
      var first = f.firstWalk(own).register(bytes);
      assertThatThrownBy(restarted::current).isInstanceOf(REFUSED);
      // The restarted World can still revoke what the previous process registered.
      assertThat(restarted.revoke(first.revision(), first.identity().digest()).revoked()).isTrue();
      assertThatThrownBy(
              () -> new WorldFirstWalkInstallationRegistry(f.dsl, f.manager, NAMESPACE, own))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void firstWalkHistoryAndLaunchModeAreRetained() {
    try (Fixture f = fixture(null)) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      var first = registry.register(firstWalkArtifact(root -> {}));
      registry.withFirstWalkLaunch(UUID.randomUUID(), () -> true);
      registry.revoke(first.revision(), first.identity().digest());
      for (String change :
          List.of(
              "UPDATE " + FIRST_WALK + " SET revoked_at=NULL",
              "UPDATE " + FIRST_WALK + " SET registered_at=clock_timestamp()",
              "DELETE FROM " + FIRST_WALK,
              "TRUNCATE " + FIRST_WALK + " CASCADE",
              "UPDATE world_first_walk_instance_snapshot SET frozen_at=clock_timestamp()",
              "DELETE FROM world_first_walk_instance_snapshot",
              "UPDATE world_runtime_instance_launch_mode SET launch_mode='FULL'",
              "DELETE FROM world_runtime_instance_launch_mode")) {
        assertThatThrownBy(() -> f.dsl.execute(change)).as(change).isNotNull();
      }
      assertThat(registry.readLatest().orElseThrow().revoked()).isTrue();
    }
  }

  @Test
  void eachInstanceKeepsItsFirstLaunchModeInBothOrders() {
    try (Fixture f = fixture(null)) {
      var firstWalk = f.firstWalk(FIRST_WALK_WORLD);
      firstWalk.register(firstWalkArtifact(root -> {}));
      var full = f.registry(new ControlledInstallationSource(artifact()));
      assertThatThrownBy(() -> full.withLaunchOwners(UUID.randomUUID(), () -> true))
          .as("a first-walk registration is never a complete installation")
          .isInstanceOf(REFUSED);
      full.register();
      UUID fullInstance = UUID.randomUUID();
      UUID firstWalkInstance = UUID.randomUUID();
      var calls = new AtomicInteger();
      full.withLaunchOwners(fullInstance, () -> true);
      firstWalk.withFirstWalkLaunch(firstWalkInstance, () -> true);

      assertThatThrownBy(() -> firstWalk.preflightFirstWalkLaunch(fullInstance))
          .isInstanceOf(REFUSED);
      assertThatThrownBy(() -> firstWalk.withFirstWalkLaunch(fullInstance, calls::incrementAndGet))
          .satisfies(refused -> assertThat(sqlState(refused)).isEqualTo("23505"));
      assertThatThrownBy(() -> full.withLaunchOwners(firstWalkInstance, calls::incrementAndGet))
          .satisfies(refused -> assertThat(sqlState(refused)).isEqualTo("23505"));
      assertThat(calls.get()).isZero();
      // Exact same-mode retries keep working.
      assertThat(full.withLaunchOwners(fullInstance, () -> true)).isTrue();
      assertThat(firstWalk.withFirstWalkLaunch(firstWalkInstance, () -> true)).isTrue();
      assertThat(f.count("world_first_walk_instance_snapshot")).isEqualTo(1);
      assertThat(f.count("world_runtime_required_owner_snapshot")).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"FULL", "FIRST_WALK"})
  void concurrentOppositeLaunchModeWaitsAndRefuses(String committedFirst) throws Exception {
    try (Fixture f = fixture(null);
        var worker = Executors.newSingleThreadExecutor()) {
      var firstWalk = f.firstWalk(FIRST_WALK_WORLD);
      firstWalk.register(firstWalkArtifact(root -> {}));
      var full = f.registry(new ControlledInstallationSource(artifact()));
      full.register();
      UUID instance = UUID.randomUUID();
      var calls = new AtomicInteger();
      var second =
          new TransactionTemplate(f.manager)
              .execute(status -> {
                f.dsl.execute(
                    "INSERT INTO world_runtime_instance_launch_mode VALUES (?,?)",
                    instance,
                    committedFirst);
                var pending =
                    worker.submit(() ->
                        committedFirst.equals("FULL")
                            ? firstWalk.withFirstWalkLaunch(instance, calls::incrementAndGet)
                            : full.withLaunchOwners(instance, calls::incrementAndGet));
                f.awaitSessionBlockedByThisTransaction();
                assertThat(pending.isDone()).isFalse();
                return pending;
              });
      assertThatThrownBy(() -> second.get(30, TimeUnit.SECONDS))
          .satisfies(refused -> assertThat(sqlState(refused)).isEqualTo("23505"));
      assertThat(calls.get()).isZero();
      assertThat(f.count("world_first_walk_instance_snapshot")).isZero();
      assertThat(f.count("world_runtime_required_owner_snapshot")).isZero();
    }
  }

  @Test
  void revocationWaitsForAnAdmittedFirstWalkWriteAndRefusesTheNext() throws Exception {
    try (Fixture f = fixture(null);
        var worker = Executors.newSingleThreadExecutor()) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      var first = registry.register(firstWalkArtifact(root -> {}));
      UUID instance = UUID.randomUUID();
      registry.withFirstWalkLaunch(instance, () -> true);
      var guard = new WorldFirstWalkConsumerGuard(registry);
      assertThatThrownBy(() -> guard.requireCurrentForWrite(instance))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("own write");
      var revoking =
          new TransactionTemplate(f.manager)
              .execute(status -> {
                assertThat(guard.requireCurrentForWrite(instance)).isEqualTo(first.identity());
                var pending =
                    worker.submit(
                        () -> registry.revoke(first.revision(), first.identity().digest()));
                f.awaitSessionBlockedByThisTransaction();
                assertThat(pending.isDone()).isFalse();
                return pending;
              });
      assertThat(revoking.get(30, TimeUnit.SECONDS).revoked()).isTrue();
      assertThatThrownBy(() -> f.lockFirstWalk(registry, instance)).isInstanceOf(REFUSED);
    }
  }

  @Test
  void aFirstWalkRegistrationThatGetsItsLockAfterItsCallEndedIsNeverWritten() throws Exception {
    try (Fixture f = fixture(null);
        var worker = Executors.newSingleThreadExecutor();
        var call = Context.current().withCancellation()) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      byte[] artifact = firstWalkArtifact(root -> {});
      var late =
          new TransactionTemplate(f.manager)
              .execute(status -> {
                f.dsl.execute(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                    "world-first-walk-registration/playable-dev");
                var pending = worker.submit(call.wrap(() -> registry.register(artifact)));
                f.awaitSessionBlockedByThisTransaction();
                call.cancel(null);
                return pending;
              });
      assertThatThrownBy(() -> late.get(30, TimeUnit.SECONDS))
          .hasRootCauseInstanceOf(REFUSED)
          .hasMessageContaining("no longer waits");
      assertThat(registry.readLatest()).isEmpty();
      assertThat(registry.register(artifact).revoked()).isFalse();
    }
  }

  @Test
  void aRevocationBetweenLaunchEntryAndTheOwnerWriteRefusesThatWrite() {
    try (Fixture f = fixture(null)) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      var first = registry.register(firstWalkArtifact(root -> {}));
      UUID instance = UUID.randomUUID();
      String receiver = f.createLaunchReceiver();
      assertThatThrownBy(() ->
              registry.withFirstWalkLaunch(
                  instance,
                  () -> {
                    registry.revoke(first.revision(), first.identity().digest());
                    return f.dsl.execute(
                        "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')",
                        instance,
                        "playable-dev");
                  }))
          .hasMessageContaining("requires its current registration");
      assertThat(f.dsl.fetchCount(DSL.table(receiver))).isZero();
    }
  }

  /**
   * A hold locks the instance row and then the registration. Activation enters with the
   * registration but releases it before it asks for the instance row, so the two cannot wait on
   * each other, even with a revocation between them.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void activationNeverKeepsTheRegistrationWhileItWaitsForTheInstanceRow(boolean revokeFirst)
      throws Exception {
    try (Fixture f = fixture(null);
        var workers = Executors.newFixedThreadPool(2)) {
      var registry = f.firstWalk(FIRST_WALK_WORLD);
      var first = registry.register(firstWalkArtifact(root -> {}));
      var guard = new WorldFirstWalkConsumerGuard(registry);
      UUID instance = UUID.randomUUID();
      String receiver = f.createLaunchReceiver();
      String lockRow =
          "SELECT status FROM " + receiver + " WHERE canonical_game_instance_id=? FOR UPDATE";
      registry.withFirstWalkLaunch(
          instance,
          () ->
              f.dsl.execute(
                  "INSERT INTO " + receiver + " VALUES (?,?,'PREPARING')",
                  instance,
                  "playable-dev"));
      var activating =
          new TransactionTemplate(f.manager)
              .execute(hold -> {
                f.dsl.fetchSingle(lockRow, instance);
                var pending =
                    workers.submit(() ->
                        registry.withFirstWalkLaunch(
                            instance,
                            () ->
                                new TransactionTemplate(f.manager)
                                    .execute(activation -> {
                                      f.dsl.fetchSingle(lockRow, instance);
                                      return f.dsl.execute(
                                          "UPDATE "
                                              + receiver
                                              + " SET status='ACTIVE'"
                                              + " WHERE canonical_game_instance_id=?",
                                          instance);
                                    })));
                f.awaitSessionBlockedByThisTransaction();
                if (revokeFirst) {
                  // Only possible while the waiting activation holds no registration lock.
                  var revoking =
                      workers.submit(
                          () -> registry.revoke(first.revision(), first.identity().digest()));
                  assertThatCode(() -> revoking.get(20, TimeUnit.SECONDS))
                      .doesNotThrowAnyException();
                  assertThatThrownBy(() -> guard.requireCurrentForWrite(instance))
                      .isInstanceOf(REFUSED);
                } else {
                  assertThat(guard.requireCurrentForWrite(instance)).isEqualTo(first.identity());
                }
                assertThat(pending.isDone()).isFalse();
                return pending;
              });
      if (revokeFirst) {
        assertThatThrownBy(() -> activating.get(30, TimeUnit.SECONDS))
            .hasMessageContaining("requires its current registration");
      } else {
        assertThat(activating.get(30, TimeUnit.SECONDS)).isEqualTo(1);
      }
    }
  }

  private static byte[] firstWalkArtifact(Consumer<ObjectNode> change) {
    try (var input =
        WorldRuntimeInstallationRegistryPostgresIntegrationTest.class.getResourceAsStream(
            "/controlled-first-walk-installation.json")) {
      var root = (ObjectNode) JSON.readTree(input);
      change.accept(root);
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(root));
    } catch (IOException unreadable) {
      throw new UncheckedIOException(unreadable);
    }
  }

  private static byte[] artifact() {
    ObjectNode root = JSON.createObjectNode();
    root.put("schema", "firemud-runtime-installation-inventory/v1");
    root.put("artifactId", UUID.randomUUID().toString());
    root.put("installationId", UUID.randomUUID().toString());
    root.put("environment", "staging");
    root.put("generation", "controlled-installation-generation");
    root.put("clusterUid", "controlled-cluster-uid");
    root.put("namespaceUid", "controlled-namespace-uid");
    root.put("namespace", NAMESPACE);
    root.put("sourceCommit", "b".repeat(40));
    root.put("renderedManifestDigest", DIGEST);
    root.put("declarationsDigest", DIGEST);
    ObjectNode executor = root.putObject("executor");
    executor.put("identity", "controlled-synthetic-protected-source/v1");
    executor.put("versionDigest", DIGEST);
    ObjectNode bindings = root.putObject("inputBindings");
    for (String category :
        List.of(
            "migrations",
            "configurations",
            "mountedResources",
            "secretContracts",
            "externalBindings")) {
      bindings.putArray(category);
    }
    ArrayNode members = root.putArray("members");
    members.add(member("entity", "entity-management-service", "APPLICATION"));
    members.add(member("world", "world-management-service", "APPLICATION"));
    members.add(member("foreign-sidecar", "", "INIT"));
    return JSON.writeValueAsBytes(root);
  }

  private static ObjectNode member(String name, String owner, String kind) {
    ObjectNode member = JSON.createObjectNode();
    member.put("workloadApiVersion", "v1");
    member.put("workloadKind", "Pod");
    member.put("workloadNamespace", NAMESPACE);
    member.put("workloadName", "controlled-runtime");
    member.put("containerKind", kind);
    member.put("containerName", name);
    member.put("image", "registry.example/controlled/" + name + "@" + DIGEST);
    member.put("ownerId", owner);
    member.put("ownership", owner.isEmpty() ? "NO_INSTANCE_STATE" : "RUNTIME_OWNER");
    ArrayNode sources = member.putArray("catalogSources");
    ArrayNode families = member.putArray("families");
    if (!owner.isEmpty()) {
      ObjectNode source = sources.addObject();
      source.put("sourceId", owner + "-sql");
      source.put("contract", owner + "/catalog/v1");
      source.put("epoch", "1");
      source.put("digest", DIGEST);
      ObjectNode family = families.addObject();
      family.put("familyId", name + "-state");
      family.put("catalogSourceId", owner + "-sql");
      family.put("replacementClass", "S3");
      ObjectNode cleanup = family.putObject("cleanupContract");
      for (String field : List.of("operation", "requestIdentity", "acknowledgement", "retention")) {
        cleanup.put(field, owner + "/" + field + "/v1");
      }
    }
    return member;
  }

  /**
   * Synthetic hold only: production custody/completeness and external installation are unproved.
   */
  private static final class ControlledInstallationSource
      implements WorldRuntimeInstallationRegistry.ProtectedInstallationSource {
    private final AtomicReference<byte[]> current;
    private final AtomicInteger closed = new AtomicInteger();
    private int activeHolds;
    private boolean transportConnected = true;
    private Runnable beforeRelease = () -> {};
    private int changeOnCheck = -1;
    private byte[] replacement;

    private ControlledInstallationSource(byte[] initial) {
      current = new AtomicReference<>(initial.clone());
    }

    private void replace(byte[] value) {
      assertThat(tryReplace(value)).isTrue();
    }

    private synchronized boolean tryReplace(byte[] value) {
      if (activeHolds != 0) return false;
      current.set(value.clone());
      return true;
    }

    private synchronized void disconnectTransport() {
      transportConnected = false;
    }

    private synchronized void reconnectTransport() {
      transportConnected = true;
    }

    private synchronized void release() {
      try {
        beforeRelease.run();
      } finally {
        activeHolds--;
        closed.incrementAndGet();
      }
    }

    @Override
    public synchronized WorldRuntimeInstallationRegistry.HeldInstallation acquireCurrent() {
      if (!transportConnected) {
        throw new WorldRuntimeInstallationRegistry.RegistryUnavailableException(
            "Controlled holder transport disconnected");
      }
      byte[] held = current.get().clone();
      activeHolds++;
      return new WorldRuntimeInstallationRegistry.HeldInstallation() {
        private int checks;

        @Override
        public byte[] exactArtifactBytes() {
          return held.clone();
        }

        @Override
        public void requireCurrent() {
          // The existing fault injection models a source that violates its hold contract.
          if (++checks == changeOnCheck) current.set(replacement.clone());
          if (!Arrays.equals(held, current.get())) {
            throw new WorldRuntimeInstallationRegistry.RegistryUnavailableException(
                "Controlled held installation changed");
          }
        }

        @Override
        public void close() {
          release();
        }
      };
    }
  }

  private static Fixture fixture(String target) {
    String schema = "world_registry_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    try {
      migration(source, schema, target).migrate();
      return new Fixture(schema, source, dsl, new DataSourceTransactionManager(source));
    } catch (RuntimeException failed) {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      throw failed;
    }
  }

  private static String sqlState(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof SQLException sqlException) return sqlException.getSQLState();
    }
    return null;
  }

  private static void assertEnabledBeforeTruncateTrigger(
      DSLContext dsl, String table, String trigger) {
    assertThat(
            dsl.fetchSingle(
                    """
                    SELECT count(*) FROM pg_trigger
                    JOIN pg_class c ON c.oid = tgrelid
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE tgrelid = to_regclass(?) AND tgname = ? AND NOT tgisinternal
                      AND tgenabled IN ('O', 'A') AND tgtype = 34
                      AND tgfoid = to_regprocedure(
                          format('%I.world_runtime_registry_immutable()', n.nspname))
                    """,
                    table, trigger)
                .get(0, Long.class))
        .as("%s has its own enabled statement-level BEFORE TRUNCATE trigger %s", table, trigger)
        .isEqualTo(1L);
  }

  private static List<String> retainedRows(DSLContext dsl, String table) {
    return dsl.fetch(
            "SELECT to_jsonb(t)::text||':'||xmin::text AS value FROM "
                + table
                + " t ORDER BY value")
        .getValues(0, String.class);
  }

  private record Fixture(
      String schema,
      DriverManagerDataSource source,
      DSLContext dsl,
      DataSourceTransactionManager manager)
      implements AutoCloseable {
    WorldRuntimeInstallationRegistry registry(ControlledInstallationSource source) {
      return new WorldRuntimeInstallationRegistry(dsl, manager, schema, NAMESPACE, source);
    }

    WorldFirstWalkInstallationRegistry firstWalk(
        WorldFirstWalkInstallationArtifact.Installation expected) {
      return new WorldFirstWalkInstallationRegistry(dsl, manager, "playable-dev", expected);
    }

    Identity lockFirstWalk(WorldFirstWalkInstallationRegistry registry, UUID instance) {
      return new TransactionTemplate(manager)
          .execute(
              status -> new WorldFirstWalkConsumerGuard(registry).requireCurrentForWrite(instance));
    }

    /** Call inside the transaction that holds the lock; only the tested worker can wait for it. */
    void awaitSessionBlockedByThisTransaction() {
      int holder = dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      var observer = DSL.using(source, SQLDialect.POSTGRES);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (observer
              .fetchSingle(
                  "SELECT count(*) FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid))",
                  holder)
              .get(0, Long.class)
          == 0) {
        assertThat(System.nanoTime()).as("a session waits for the lock").isLessThan(deadline);
        Thread.onSpinWait();
      }
    }

    String createLaunchReceiver() {
      // Separate schema avoids changing the genuine World catalog. This table exercises only
      // the installed predicate; no canonical materialization guards are removed or bypassed.
      String receiver = probeSchema() + ".launch_receiver";
      dsl.execute("CREATE SCHEMA " + probeSchema());
      dsl.execute(
          "CREATE TABLE "
              + receiver
              + "(canonical_game_instance_id UUID PRIMARY KEY,canonical_target_namespace TEXT,status TEXT)");
      dsl.execute(
          "CREATE TRIGGER controlled_launch_predicate BEFORE INSERT OR UPDATE ON "
              + receiver
              + " FOR EACH ROW EXECUTE FUNCTION "
              + schema
              + ".world_require_registered_launch_owners()");
      return receiver;
    }

    String probeSchema() {
      return schema + "_probe";
    }

    long count(String table) {
      return dsl.fetchSingle("SELECT count(*) FROM " + table).get(0, Long.class);
    }

    List<String> retainedRows(String table) {
      return WorldRuntimeInstallationRegistryPostgresIntegrationTest.retainedRows(dsl, table);
    }

    DSLContext installTerminationProbe() {
      String probe = probeSchema();
      dsl.execute("CREATE SCHEMA " + probe);
      var probeSource =
          new DriverManagerDataSource(source.getUrl(), source.getUsername(), source.getPassword());
      probeSource.setSchema(probe);
      DSLContext receiver = DSL.using(probeSource, SQLDialect.POSTGRES);
      receiver.execute(
          """
          CREATE TABLE world_instance (
              canonical_game_instance_id UUID UNIQUE,
              canonical_target_namespace VARCHAR(63) NOT NULL,
              canonical_tenant_id UUID NOT NULL,
              playable_state_namespace_id UUID NOT NULL,
              playable_state_scope VARCHAR(16) NOT NULL,
              status VARCHAR(32) NOT NULL,
              lifecycle_epoch BIGINT NOT NULL,
              termination_request_id VARCHAR(128))
          """);
      for (String table :
          List.of(
              "world_runtime_required_owner_snapshot",
              "world_runtime_termination_owner_snapshot",
              "world_runtime_termination_owner_ack")) {
        receiver.execute(
            "CREATE TABLE " + table + " (LIKE " + schema + "." + table + " INCLUDING ALL)");
      }
      receiver.execute(
          "CREATE VIEW world_runtime_installation_current AS SELECT * FROM "
              + schema
              + ".world_runtime_installation_current");

      // Install the deployed bodies and constraints in the probe against its controlled
      // lifecycle relation. Keep the genuine service's schema and authorization guards intact.
      for (String definition :
          dsl.fetch(
                  """
                  SELECT 'ALTER TABLE ' || c.relname || ' ADD CONSTRAINT ' || quote_ident(k.conname)
                      || ' ' || pg_get_constraintdef(k.oid)
                  FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid
                  WHERE k.connamespace=?::regnamespace AND k.contype='f'
                      AND c.relname IN ('world_runtime_termination_owner_snapshot',
                                        'world_runtime_termination_owner_ack')
                  """,
                  schema)
              .getValues(0, String.class)) {
        receiver.execute(definition.replace(schema, probe));
      }
      for (String definition :
          dsl.fetch(
                  """
                  SELECT pg_get_functiondef(p.oid) FROM pg_proc p
                  WHERE p.pronamespace=?::regnamespace
                      AND (p.proname LIKE 'world_runtime_%termination%'
                           OR p.proname='world_runtime_registry_immutable')
                  """,
                  schema)
              .getValues(0, String.class)) {
        receiver.execute(definition.replace(schema, probe));
      }
      assertThat(
              dsl.fetchSingle(
                      """
                      SELECT count(*) FROM pg_trigger t
                      JOIN pg_class c ON c.oid=t.tgrelid
                      WHERE c.relnamespace=?::regnamespace AND NOT t.tgisinternal
                          AND t.tgenabled='O'
                          AND (c.relname, t.tgname) IN (
                              ('world_runtime_termination_owner_snapshot',
                               'world_runtime_termination_snapshot_exact'),
                              ('world_runtime_termination_owner_snapshot',
                               'world_runtime_termination_snapshot_immutable'),
                              ('world_runtime_termination_owner_ack',
                               'world_runtime_termination_ack_exact'),
                              ('world_runtime_termination_owner_ack',
                               'world_runtime_termination_ack_immutable'))
                      """,
                      schema)
                  .get(0, Long.class))
          .as("Installed termination ledger row guards fire in ordinary sessions")
          .isEqualTo(4L);
      for (String definition :
          dsl.fetch(
                  """
                  SELECT pg_get_triggerdef(t.oid) FROM pg_trigger t
                  JOIN pg_class c ON c.oid=t.tgrelid
                  WHERE c.relnamespace=?::regnamespace AND NOT t.tgisinternal
                      AND (t.tgname='world_runtime_capture_termination_owners'
                           OR c.relname IN ('world_runtime_termination_owner_snapshot',
                                            'world_runtime_termination_owner_ack'))
                  """,
                  schema)
              .getValues(0, String.class)) {
        receiver.execute(definition.replace(schema, probe));
      }
      return receiver;
    }

    @Override
    public void close() {
      dsl.execute("DROP SCHEMA IF EXISTS " + probeSchema() + " CASCADE");
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }
}
