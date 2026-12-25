package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.PickupOutcome;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.PickupReservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.PickupTerminalReceipt;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL proof of durable same-region MOVE root reservation and actor serialization. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalMovementRootRepositoryPostgresIntegrationTest {
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
  private static final UUID TENANT_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID GAME_INSTANCE_ID =
      UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID NAMESPACE_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID CHARACTER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID REGION_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
  private static final UUID CANONICAL_REGION_ID =
      UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final UUID CAPTURE_ID = UUID.fromString("99999999-9999-4999-8999-999999999999");
  private static final long REGION_EPOCH = 7;
  private static final long EXECUTOR_FENCE = 11;
  private static final UUID PICKUP_EFFECT_ID =
      UUID.fromString("10000000-0000-7000-8000-000000000001");
  private static final String PICKUP_DIGEST = "sha256:" + "b".repeat(64);
  private static final String ENTITY_TERMINAL_DIGEST = "sha256:" + "c".repeat(64);

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private String schema;
  private DriverManagerDataSource dataSource;
  private DSLContext dsl;
  private CanonicalMovementRootRepository repository;

  @BeforeEach
  void allocateIsolatedOwnerSchema() {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    schema = "gs_move_root_" + UUID.randomUUID().toString().replace("-", "");
    dataSource =
        CanonicalGameplayIssuerTestFixtures.dataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), schema);
  }

  @AfterEach
  void dropOwnedSchema() {
    if (schema != null) {
      CanonicalGameplayIssuerTestFixtures.dropSchema(
          dataSource, schema, "Could not drop isolated MOVE root test schema");
    }
  }

  @Test
  void sameActorMoveWaitsForWorldReceiptThenReceivesANewUuidV7Root() {
    migrateCurrentSchema();
    CanonicalMovementPlan firstPlan = plan("command-first", 101, 4, 102);

    var firstRoot = repository.reserve(firstPlan).orElseThrow();
    assertThat(firstRoot.effectId().version()).isEqualTo(7);
    assertThat(firstRoot.requestDigest()).isEqualTo(firstPlan.digest());
    assertThat(firstRoot.applied()).isFalse();

    var exactReplay = repository.reserve(firstPlan).orElseThrow();
    assertThat(exactReplay).isEqualTo(firstRoot);

    CanonicalMovementPlan reboundCommand =
        new CanonicalMovementPlan(
            firstPlan.tenantId(),
            firstPlan.gameInstanceId(),
            firstPlan.namespaceId(),
            firstPlan.playableStateScope(),
            firstPlan.characterId(),
            firstPlan.regionId(),
            firstPlan.regionEpoch(),
            firstPlan.executorFence(),
            firstPlan.commandId(),
            firstPlan.fromRoomId(),
            firstPlan.fromLocationVersion(),
            103);
    assertThatThrownBy(() -> repository.reserve(reboundCommand))
        .isInstanceOf(IllegalStateException.class);
    assertThat(rootCount()).isEqualTo(1L);
    assertThat(repository.reserve(firstPlan)).contains(firstRoot);

    CanonicalMovementPlan nextPlan = plan("command-next", 102, 5, 103);
    assertThat(repository.reserve(nextPlan)).isEmpty();
    assertThat(rootCount()).isEqualTo(1L);

    var receipt =
        new CanonicalMovementRootRepository.WorldReceipt(
            firstRoot.effectId(), firstRoot.requestDigest(), nextPlan.fromRoomId(), 5);
    assertThat(repository.complete(firstPlan, receipt)).isTrue();
    assertThat(repository.complete(firstPlan, receipt)).isTrue();
    var completedReplay = repository.reserve(firstPlan).orElseThrow();
    assertThat(completedReplay.effectId()).isEqualTo(firstRoot.effectId());
    assertThat(completedReplay.requestDigest()).isEqualTo(firstRoot.requestDigest());
    assertThat(completedReplay.applied()).isTrue();

    var nextRoot = repository.reserve(nextPlan).orElseThrow();
    assertThat(nextRoot.effectId().version()).isEqualTo(7);
    assertThat(nextRoot.effectId()).isNotEqualTo(firstRoot.effectId());
    assertThat(nextRoot.requestDigest()).isEqualTo(nextPlan.digest());
    assertThat(nextRoot.applied()).isFalse();
    assertThat(rootCount()).isEqualTo(2L);
  }

  @Test
  void recoversOriginalMoveAfterWorldChangesTheRoomAndRejectsAnotherActor() {
    migrateCurrentSchema();
    var plan = plan("recover-command", 101, 4, 102);
    var command = CanonicalMovementRootRepository.CommandActor.of(plan);
    assertThat(repository.readRetained(command)).isEmpty();
    var root = repository.reserve(plan).orElseThrow();

    var expectedDispatch = new CanonicalMovementRootRepository.RetainedMove(plan, root);
    repository.requirePendingDispatch(expectedDispatch);
    var conflictingDispatch =
        new CanonicalMovementRootRepository.RetainedMove(
            plan,
            new CanonicalMovementRootRepository.Root(
                UUID.randomUUID(), root.requestDigest(), false));
    assertThatThrownBy(() -> repository.requirePendingDispatch(conflictingDispatch))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact pending movement root unavailable");

    var resumed = new CanonicalMovementRootRepository(dsl);
    var retained = resumed.readRetained(command).orElseThrow();
    assertThat(retained.plan()).isEqualTo(plan);
    assertThat(retained.root()).isEqualTo(root);

    var receipt =
        new CanonicalMovementRootRepository.WorldReceipt(
            root.effectId(), root.requestDigest(), 102, 5);
    assertThat(resumed.complete(retained.plan(), receipt)).isTrue();
    assertThat(resumed.readRetained(command).orElseThrow().root().applied()).isTrue();
    assertThatThrownBy(() -> resumed.requirePendingDispatch(expectedDispatch))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact pending movement root unavailable");

    var otherActor =
        new CanonicalMovementRootRepository.CommandActor(
            TENANT_ID,
            GAME_INSTANCE_ID,
            plan.commandId(),
            NAMESPACE_ID,
            "SHARED",
            CANONICAL_REGION_ID);
    assertThatThrownBy(() -> resumed.readRetained(otherActor))
        .isInstanceOf(IllegalStateException.class);
    assertThat(rootCount()).isEqualTo(1L);
  }

  @Test
  void firstWalkIncarnationRefusesAMoveOnlyInARegionThatNeverRan() {
    migrateCurrentSchema();
    var plan = plan("first-walk-open-move", 101, 4, 102);
    repository.reserve(plan).orElseThrow();
    var source =
        new OrdinaryDevRegionIncarnationSource(
            deadline -> {
              throw new UnsupportedOperationException("World was asked");
            },
            dsl);
    var region =
        new CanonicalGameplayRegionIncarnationSource.RegionScope(
            TENANT_ID,
            GAME_INSTANCE_ID,
            REGION_ID,
            CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                TENANT_ID, GAME_INSTANCE_ID, REGION_ID));
    // The region ran before, so its next owner can end this open move.
    assertThatThrownBy(() -> source.readCurrent(region)).hasRootCauseMessage("World was asked");

    dsl.execute(
        "DELETE FROM game_session_region_runtime_status"
            + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
        TENANT_ID,
        GAME_INSTANCE_ID,
        REGION_ID);
    var neverRan =
        new OrdinaryDevRegionIncarnationSource(
            deadline -> {
              throw new UnsupportedOperationException("World was asked");
            },
            dsl);
    assertThatThrownBy(() -> neverRan.readCurrent(region))
        .hasRootCauseMessage("Region has a MOVE from before its first run");
  }

  @Test
  void staleFenceAndPausedRegionDoNotAllocateMovementRoots() {
    migrateCurrentSchema();
    CanonicalMovementPlan staleFence =
        new CanonicalMovementPlan(
            TENANT_ID,
            GAME_INSTANCE_ID,
            NAMESPACE_ID,
            "SHARED",
            CHARACTER_ID,
            REGION_ID,
            REGION_EPOCH,
            EXECUTOR_FENCE - 1,
            "stale-fence-command",
            101,
            4,
            102);
    assertThat(repository.reserve(staleFence)).isEmpty();

    dsl.execute(
        "UPDATE game_session_region_runtime_status SET paused = true"
            + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
        TENANT_ID,
        GAME_INSTANCE_ID,
        REGION_ID);
    assertThat(repository.reserve(plan("paused-command", 101, 4, 102))).isEmpty();
    assertThat(rootCount()).isZero();
  }

  @Test
  void moveAndPickupWaitForTheOtherExactTerminalAcrossOwnerRecreation() {
    migrateCurrentSchema();
    var move = plan("movement-before-pickup", 101, 4, 102);
    var root = repository.reserve(move).orElseThrow();
    var pickup = pickup(102, PICKUP_DIGEST);
    var subsequentMove = plan("movement-after-pickup", 102, 5, 103);

    var resumed = new CanonicalMovementRootRepository(dsl);
    assertThat(resumed.reservePickup(pickup)).isEmpty();
    assertThat(
            resumed.complete(
                move,
                new CanonicalMovementRootRepository.WorldReceipt(
                    root.effectId(), root.requestDigest(), 102, 5)))
        .isTrue();
    var pending = resumed.reservePickup(pickup).orElseThrow();
    assertThat(pending.reservation()).isEqualTo(pickup);
    assertThat(pending.terminal()).isNull();

    var restarted = new CanonicalMovementRootRepository(dsl);
    assertThat(restarted.reservePickup(pickup)).contains(pending);
    assertThat(restarted.reserve(subsequentMove)).isEmpty();
    assertThatThrownBy(() -> restarted.reservePickup(pickup(101, PICKUP_DIGEST)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> restarted.reservePickup(pickup(102, "sha256:" + "d".repeat(64))))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            restarted.completePickup(
                pickup,
                new PickupTerminalReceipt(
                    pickup(101, PICKUP_DIGEST), PickupOutcome.APPLIED, ENTITY_TERMINAL_DIGEST)))
        .isFalse();
    assertThat(restarted.reserve(subsequentMove)).isEmpty();

    var terminal = new PickupTerminalReceipt(pickup, PickupOutcome.APPLIED, ENTITY_TERMINAL_DIGEST);
    assertThat(restarted.completePickup(pickup, terminal)).isTrue();
    assertThat(resumed.completePickup(pickup, terminal)).isTrue();
    assertThat(resumed.reservePickup(pickup).orElseThrow().terminal()).isEqualTo(terminal);
    assertThat(
            resumed.completePickup(
                pickup,
                new PickupTerminalReceipt(
                    pickup, PickupOutcome.NOT_APPLIED, ENTITY_TERMINAL_DIGEST)))
        .isFalse();
    assertThat(resumed.reserve(subsequentMove)).isPresent();
  }

  @Test
  void currentFenceCanReconcileTheOriginalPickupAfterTakeover() {
    migrateCurrentSchema();
    var pickup = pickup(102, PICKUP_DIGEST);
    assertThat(repository.readRetainedPickupUnderFence(pickup, EXECUTOR_FENCE)).isEmpty();
    var pending = repository.reservePickup(pickup).orElseThrow();
    long nextFence = EXECUTOR_FENCE + 1;
    dsl.execute(
        """
        UPDATE game_session_region_runtime_status
        SET executor_fence = ?, lease_token_correlation = ?
        WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
        """,
        nextFence,
        "b".repeat(64),
        TENANT_ID,
        GAME_INSTANCE_ID,
        REGION_ID);

    var successor = new CanonicalMovementRootRepository(dsl);
    var terminal = new PickupTerminalReceipt(pickup, PickupOutcome.APPLIED, ENTITY_TERMINAL_DIGEST);
    assertThat(repository.completePickup(pickup, terminal)).isFalse();
    assertThat(successor.readRetainedPickupUnderFence(pickup, EXECUTOR_FENCE)).isEmpty();
    assertThat(successor.readRetainedPickupUnderFence(pickup, nextFence + 1)).isEmpty();
    assertThat(successor.readRetainedPickupUnderFence(pickup, nextFence)).contains(pending);
    var wrongRoom = pickup(101, PICKUP_DIGEST);
    assertThatThrownBy(() -> successor.readRetainedPickupUnderFence(wrongRoom, nextFence))
        .isInstanceOf(IllegalStateException.class);
    var changedEpoch = pickup(PICKUP_EFFECT_ID, 102, PICKUP_DIGEST, REGION_EPOCH + 1);
    assertThat(successor.readRetainedPickupUnderFence(changedEpoch, nextFence)).isEmpty();
    assertThat(successor.completePickupUnderFence(pickup, terminal, nextFence + 1)).isFalse();
    assertThat(
            successor.completePickupUnderFence(
                pickup,
                new PickupTerminalReceipt(wrongRoom, PickupOutcome.APPLIED, ENTITY_TERMINAL_DIGEST),
                nextFence))
        .isFalse();
    var subsequentMove =
        new CanonicalMovementPlan(
            TENANT_ID,
            GAME_INSTANCE_ID,
            NAMESPACE_ID,
            "SHARED",
            CHARACTER_ID,
            REGION_ID,
            REGION_EPOCH,
            nextFence,
            "move-after-takeover",
            102,
            5,
            103);
    assertThat(successor.reserve(subsequentMove)).isEmpty();

    assertThat(successor.completePickupUnderFence(pickup, terminal, nextFence)).isTrue();
    assertThat(successor.completePickupUnderFence(pickup, terminal, nextFence)).isTrue();
    var settled = successor.readRetainedPickupUnderFence(pickup, nextFence).orElseThrow();
    assertThat(settled.reservation()).isEqualTo(pickup);
    assertThat(settled.terminal()).isEqualTo(terminal);
    assertThat(successor.reserve(subsequentMove)).isPresent();
  }

  @Test
  void retainedEffectIdCannotBeReusedForTheOtherSpatialOperation() {
    migrateCurrentSchema();
    var firstMove = plan("move-with-claimed-effect", 101, 4, 102);
    var retainedMove = repository.reserve(firstMove).orElseThrow();
    assertThat(
            repository.complete(
                firstMove,
                new CanonicalMovementRootRepository.WorldReceipt(
                    retainedMove.effectId(), retainedMove.requestDigest(), 102, 5)))
        .isTrue();
    assertThatThrownBy(() ->
            repository.reservePickup(
                pickup(retainedMove.effectId(), 102, PICKUP_DIGEST, REGION_EPOCH)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("PICKUP root is already retained for MOVE");

    var pickup = pickup(102, PICKUP_DIGEST);
    assertThat(repository.reservePickup(pickup)).isPresent();
    assertThat(
            repository.completePickup(
                pickup,
                new PickupTerminalReceipt(pickup, PickupOutcome.APPLIED, ENTITY_TERMINAL_DIGEST)))
        .isTrue();
    // Substitute the allocator only in this test schema to exercise an actual scalar collision.
    dsl.execute(
        "ALTER TABLE game_session_movement_root ALTER COLUMN effect_id SET DEFAULT {0}",
        DSL.inline(PICKUP_EFFECT_ID));
    var secondMove = plan("move-with-colliding-effect", 102, 5, 103);
    assertThatThrownBy(() -> repository.reserve(secondMove))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("MOVE root is already retained for PICKUP");
    assertThat(repository.readRetained(secondMove)).isEmpty();
    assertThat(rootCount()).isEqualTo(1L);
  }

  @Test
  void migrationRetainsPreexistingRegionAndCatalogEvidenceThenAllowsFirstMoveRoot() {
    CanonicalGameplayIssuerTestFixtures.migrateSchema(
        dataSource, schema, MIGRATION_LOCATION, "1074.1");
    dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    insertCurrentRegion(dsl, false);
    var originalRegion =
        dsl.fetchOne(
            "SELECT * FROM game_session_region_runtime_status"
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
            TENANT_ID,
            GAME_INSTANCE_ID,
            REGION_ID);
    List<org.jooq.Record> originalCatalogEpochs =
        dsl.fetch(
            "SELECT catalog_epoch, catalog_bytes, catalog_digest"
                + " FROM game_session_runtime_family_catalog_epoch ORDER BY catalog_epoch");
    assertThat(originalRegion).isNotNull();
    assertThat(originalCatalogEpochs).isNotEmpty();

    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATION_LOCATION, null);
    var retainedRegion =
        dsl.fetchOne(
            "SELECT * FROM game_session_region_runtime_status"
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
            TENANT_ID,
            GAME_INSTANCE_ID,
            REGION_ID);
    assertThat(retainedRegion).isEqualTo(originalRegion);
    List<org.jooq.Record> retainedCatalogEpochs =
        dsl.fetch(
            "SELECT catalog_epoch, catalog_bytes, catalog_digest"
                + " FROM game_session_runtime_family_catalog_epoch"
                + " WHERE catalog_epoch <= ? ORDER BY catalog_epoch",
            originalCatalogEpochs.getLast().get("catalog_epoch", Long.class));
    assertThat(retainedCatalogEpochs).containsExactlyElementsOf(originalCatalogEpochs);

    repository = new CanonicalMovementRootRepository(dsl);
    assertThat(rootCount()).isZero();
    var plan = plan("post-migration-command", 101, 4, 102);
    var root = repository.reserve(plan).orElseThrow();
    assertThat(root.effectId().version()).isEqualTo(7);
    assertThat(root.requestDigest()).isEqualTo(plan.digest());
    assertThat(root.applied()).isFalse();
    assertThat(rootCount()).isEqualTo(1L);
  }

  private void migrateCurrentSchema() {
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATION_LOCATION, null);
    dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    insertCurrentRegion(dsl, false);
    repository = new CanonicalMovementRootRepository(dsl);
  }

  private CanonicalMovementPlan plan(
      String commandId, long fromRoomId, long fromLocationVersion, long toRoomId) {
    return new CanonicalMovementPlan(
        TENANT_ID,
        GAME_INSTANCE_ID,
        NAMESPACE_ID,
        "SHARED",
        CHARACTER_ID,
        REGION_ID,
        REGION_EPOCH,
        EXECUTOR_FENCE,
        commandId,
        fromRoomId,
        fromLocationVersion,
        toRoomId);
  }

  private static PickupReservation pickup(long roomId, String requestDigest) {
    return pickup(PICKUP_EFFECT_ID, roomId, requestDigest, REGION_EPOCH);
  }

  private static PickupReservation pickup(
      UUID effectId, long roomId, String requestDigest, long regionEpoch) {
    return new PickupReservation(
        TENANT_ID,
        GAME_INSTANCE_ID,
        effectId,
        requestDigest,
        NAMESPACE_ID,
        "SHARED",
        CHARACTER_ID,
        41,
        roomId,
        REGION_ID,
        regionEpoch,
        EXECUTOR_FENCE);
  }

  private long rootCount() {
    return dsl.fetchSingle("SELECT count(*) FROM game_session_movement_root").get(0, Long.class);
  }

  private static void insertCurrentRegion(DSLContext dsl, boolean paused) {
    String digest = "a".repeat(64);
    dsl.execute(
        """
        INSERT INTO game_session_region_runtime_status
            (tenant_id, game_instance_id, canonical_region_id, region_id, tenant_region_tag,
             lifecycle_epoch, lifecycle_row_version, lifecycle_request_bytes, capture_id,
             graph_sha256, preparation_input_digest, region_epoch, executor_fence,
             lease_token_correlation, owner_service, owner_instance_id, paused,
             last_committed_tick_id, updated_at)
        VALUES (?, ?, ?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?, ?,
                'game-session-service', 'movement-root-test-owner', ?, -1, CURRENT_TIMESTAMP)
        """,
        TENANT_ID,
        GAME_INSTANCE_ID,
        CANONICAL_REGION_ID,
        REGION_ID,
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(TENANT_ID, GAME_INSTANCE_ID, REGION_ID),
        "synthetic-movement-test-region".getBytes(StandardCharsets.UTF_8),
        CAPTURE_ID,
        digest,
        "sha256:" + digest,
        REGION_EPOCH,
        EXECUTOR_FENCE,
        digest,
        paused);
  }
}
