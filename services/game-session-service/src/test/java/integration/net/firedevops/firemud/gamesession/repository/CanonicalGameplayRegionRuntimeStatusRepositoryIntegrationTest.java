package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.ConnectionProvider;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListener;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanonicalGameplayRegionRuntimeStatusRepositoryIntegrationTest
    extends CanonicalGameplayRegionRuntimeStatusRepositoryIntegrationTestSupport {
  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  PostgreSQLContainer<?> postgresContainer() {
    return POSTGRES;
  }

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @BeforeAll
  void initializePublicRuntimeStatusSchema() {
    migratePublicRuntimeStatusSchema();
  }

  @Test
  void initializesOnlyAnAbsentRegionAtItsFirstEpochAndFirstTick() {
    assertThatThrownBy(() ->
            repository.installOwner(
                source,
                2L,
                null,
                FIRST_LEASE_CORRELATION,
                "game-session-service",
                "instance-a",
                Instant.parse("2026-10-26T00:00:00Z")))
        .isInstanceOf(IllegalStateException.class);
    assertThat(repository.find(source)).isEmpty();

    var installed =
        repository.installOwner(
            source,
            1L,
            null,
            FIRST_LEASE_CORRELATION,
            "game-session-service",
            "instance-a",
            Instant.parse("2026-10-26T00:00:01Z"));

    assertThat(installed.tenantRegionTag())
        .isEqualTo(
            CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                TENANT_ID, source.gameInstanceId(), OPERATIONAL_REGION_ID));
    assertThat(installed.regionEpoch()).isEqualTo(1L);
    assertThat(installed.lifecycleEpoch()).isEqualTo(4L);
    assertThat(installed.lastCommittedTickId()).isEqualTo(-1L);
    assertThat(installed.executorFence()).isPositive();
    assertThat(repository.find(source)).contains(installed);
  }

  @Test
  void ownerReadRejectsAnAmbientSynchronizationContext() {
    try {
      TransactionSynchronizationManager.initSynchronization();
      assertThatThrownBy(() -> repository.find(source)).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void pausedPredecessorRefusesReplacementWithoutConsumingFenceAndAllowsExactReplay()
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      Instant now = Instant.parse("2026-10-26T00:00:01Z");
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      var initial = proof.prior;
      var preparation = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      proof.sql.execute(
          "UPDATE game_session_region_runtime_status SET paused = true"
              + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
          proof.scope.tenantId(),
          proof.scope.gameInstanceId(),
          proof.scope.regionId());
      var paused = statusRepository.find(proof.scope).orElseThrow();
      assertThat(paused.paused()).isTrue();
      long fenceBefore = fenceSequenceValue(proof.sql);

      for (var prior : java.util.List.of(initial, paused)) {
        assertThatThrownBy(() ->
                statusRepository.installOwner(
                    proof.scope,
                    1L,
                    prior,
                    SECOND_LEASE_CORRELATION,
                    "game-session-service",
                    "instance-b",
                    now,
                    null,
                    preparation))
            .hasMessage("Canonical Game Session region ownership is unavailable")
            .hasRootCauseInstanceOf(
                CanonicalGameplayRegionRuntimeStatusRepository.ExistingOwnerReplacementRefused
                    .class);
      }
      assertThat(
              statusRepository.installOwner(
                  proof.scope,
                  1L,
                  paused,
                  initial.leaseTokenCorrelation(),
                  initial.ownerService(),
                  initial.ownerInstanceId(),
                  now,
                  null,
                  preparation))
          .isEqualTo(paused);
      assertThat(statusRepository.find(proof.scope)).contains(paused);
      assertThat(fenceSequenceValue(proof.sql)).isEqualTo(fenceBefore);
    }
  }

  @Test
  void frozenHumanOwnerTransferRetainsRuntimeSource() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transfer = proof.begin();
      var row =
          CanonicalGameplayRegionOwnerTransferRepository.observationCurrent(proof.sql, transfer);
      assertThat(row.get("world_source_kind", String.class))
          .isEqualTo(CanonicalGameplayRegionRuntimeStatusRepository.HUMAN_CAPTURE_SOURCE_KIND);
      var observed = CanonicalGameplayRegionRuntimeStatusRepository.toStatus(row);
      assertThat(observed.captureId()).isEqualTo(proof.prior.captureId());
      assertThat(observed.graphSha256()).isEqualTo(proof.prior.graphSha256());
    }
  }

  @Test
  void pausedPredecessorHoldsNewFenceCustodyAndAllowsRetainedObservation() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transfer = proof.begin();
      var item =
          proof
              .transfers
              .within(transferDeadline(), ignored -> proof.transfers.capture(transfer))
              .getFirst();
      String captured = proof.itemImage(transfer);
      String frozen = proof.transferImage(transfer);
      setTransferPredecessorPaused(proof, true);
      proof.transfers.within(
          transferDeadline(),
          budget -> {
            var before =
                proof.receiver.observeForRegionOwnerTransfer(transfer, item.ordinal(), budget);
            assertThatThrownBy(() -> proof.transfers.fenceDispatch(item, before))
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("requireUnpausedPredecessor");
            return null;
          });
      assertThat(proof.itemImage(transfer)).isEqualTo(captured);
      assertThat(proof.transferImage(transfer)).isEqualTo(frozen);
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();

      setTransferPredecessorPaused(proof, false);
      proof.transfers.within(
          transferDeadline(),
          budget -> {
            var before =
                proof.receiver.observeForRegionOwnerTransfer(transfer, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            var owner = proof.capacity(proof.sql).forTransferBudget(budget);
            String dispatched = proof.itemImage(transfer);
            setTransferPredecessorPaused(proof, true);
            assertThatThrownBy(
                    () -> owner.fenceForTransfer(item, dispatch, budget.absoluteDeadlineMillis()))
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("requireUnpausedPredecessor");
            assertThat(proof.itemImage(transfer)).isEqualTo(dispatched);
            setTransferPredecessorPaused(proof, false);
            assertThatThrownBy(() ->
                    owner.fenceForTransfer(
                        item,
                        dispatch,
                        budget.absoluteDeadlineMillis(),
                        () -> setTransferPredecessorPaused(proof, true)))
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("requireUnpausedPredecessor");
            assertThat(dispatch.sealedNonce()).isNotNull();
            return null;
          });
      String prepared = proof.itemImage(transfer);
      assertThat(prepared).contains("\"fence_apply_issued\": false");
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer_item SET fence_apply_issued=true"
                      + " WHERE transfer_id=? AND target_ordinal=?",
                  transfer,
                  item.ordinal()))
          .isInstanceOfSatisfying(
              DataAccessException.class,
              refusal -> {
                assertThat(refusal.sqlState()).isEqualTo("23514");
                assertThat(refusal)
                    .hasMessageContaining(
                        "Region fence custody requires the exact unpaused predecessor");
              });
      assertThat(proof.itemImage(transfer)).isEqualTo(prepared);
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();

      setTransferPredecessorPaused(proof, false);
      proof.fence(item);
      assertThat(proof.physicalExecutionExists(proof.execution)).isTrue();
      String applied = proof.itemImage(transfer);
      var capacity = proof.capacity(proof.sql);
      var retained = capacity.readTransferFence(item, transferDeadline());
      assertThat(retained).isNotNull();
      setTransferPredecessorPaused(proof, true);
      var paused = capacity.readTransferFence(item, transferDeadline());
      assertThat(paused).isNotNull();
      assertThat(paused.executionDigest()).isEqualTo(retained.executionDigest());
      assertThat(paused.canonicalReadback()).isEqualTo(retained.canonicalReadback());
      assertThat(proof.itemImage(transfer)).isEqualTo(applied);
      assertThat(proof.currentOwner().executorFence()).isEqualTo(proof.prior.executorFence());
    }
  }

  private static void setTransferPredecessorPaused(TransferSqlProof proof, boolean paused) {
    assertThat(
            proof.sql.execute(
                "UPDATE game_session_region_runtime_status SET paused=?"
                    + " WHERE tenant_id=? AND game_instance_id=? AND region_id=? AND executor_fence=?",
                paused,
                proof.scope.tenantId(),
                proof.scope.gameInstanceId(),
                proof.scope.regionId(),
                proof.prior.executorFence().longValueExact()))
        .isEqualTo(1);
  }

  @Test
  void replacementPreservesAdvancedTimelineAndAtomicallyAdvancesInstalledMarker() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      var initial = proof.prior;
      var preparation = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      assertThat(preparation.phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
      long sequenceAfterInstall = fenceSequenceValue(proof.sql);
      var sameGrantRetry =
          statusRepository.installOwner(
              proof.scope,
              1L,
              initial,
              initial.leaseTokenCorrelation(),
              initial.ownerService(),
              initial.ownerInstanceId(),
              Instant.parse("2026-10-26T00:00:01Z"),
              null,
              preparation);

      assertThat(sameGrantRetry).isEqualTo(initial);
      assertThat(fenceSequenceValue(proof.sql)).isEqualTo(sequenceAfterInstall);

      proof.sql.execute(
          "UPDATE game_session_region_runtime_status"
              + " SET last_committed_tick_batch_id = 'batch-7', last_committed_tick_id = 7"
              + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
          proof.scope.tenantId(),
          proof.scope.gameInstanceId(),
          proof.scope.regionId());
      var current = statusRepository.find(proof.scope).orElseThrow();
      var candidate = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      assertThat(
              statusRepository.matchesCurrentInstalledTimelineInitialization(
                  preparation,
                  candidate,
                  proof.scope,
                  proof.region.installation().incarnation,
                  current))
          .isTrue();

      var replacement =
          statusRepository.installOwner(
              proof.scope,
              1L,
              current,
              SECOND_LEASE_CORRELATION,
              "game-session-service",
              "instance-b",
              Instant.parse("2026-10-26T00:00:02Z"),
              null,
              candidate);

      assertThat(replacement.regionEpoch()).isEqualTo(1L);
      assertThat(replacement.executorFence()).isGreaterThan(initial.executorFence());
      assertThat(replacement.leaseTokenCorrelation()).isEqualTo(SECOND_LEASE_CORRELATION);
      assertThat(replacement.ownerInstanceId()).isEqualTo("instance-b");
      assertThat(replacement.lastCommittedTickId()).isEqualTo(7L);
      assertThat(replacement.lastCommittedTickBatchId()).isEqualTo("batch-7");
      var installedMarker = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      assertThat(installedMarker.leaseTokenCorrelation()).isEqualTo(SECOND_LEASE_CORRELATION);
      assertThat(installedMarker.executorFence()).isEqualTo(replacement.executorFence());
      assertThat(installedMarker.lastCommittedTickId()).isEqualTo(-1L);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      """
                      SELECT owner.xmin = marker.xmin AS same_transaction
                      FROM game_session_region_runtime_status owner
                      JOIN game_session_region_timeline_preparation marker
                        USING (tenant_id, game_instance_id, region_id)
                      WHERE marker.initialization_operation_id = ?
                        AND owner.tenant_id = ? AND owner.game_instance_id = ? AND owner.region_id = ?
                      """,
                      installedMarker.operationId(),
                      proof.scope.tenantId(),
                      proof.scope.gameInstanceId(),
                      proof.scope.regionId())
                  .get("same_transaction", Boolean.class))
          .as("the exact owner and installed marker were written in the same transaction")
          .isTrue();
      assertThat(
              statusRepository.matchesCurrentInstalledTimelineInitialization(
                  candidate,
                  installedMarker,
                  proof.scope,
                  proof.region.installation().incarnation,
                  replacement))
          .isTrue();

      assertThatThrownBy(() ->
              statusRepository.installOwner(
                  proof.scope,
                  1L,
                  current,
                  FIRST_LEASE_CORRELATION,
                  "game-session-service",
                  "instance-a",
                  Instant.parse("2026-10-26T00:00:03Z"),
                  null,
                  candidate))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(proof.scope)).contains(replacement);
    }
  }

  @Test
  void sameNaturalScopeRejectsChangedWorldCaptureEvidence() {
    repository.installOwner(
        source,
        1L,
        null,
        FIRST_LEASE_CORRELATION,
        "game-session-service",
        "instance-a",
        Instant.parse("2026-10-26T00:00:01Z"));

    assertThatThrownBy(() ->
            repository.find(
                source(
                    source.gameInstanceId(), new UUID(0x6666666666666666L, 0x8666666666666666L))))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void ownerGrantAcceptsOnlyChangedLifecycleReadCorrelationAndKeepsInitialRequestBytes()
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      var initial = proof.prior;
      var preparation = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      var laterRequest =
          lifecycleRequest(
              proof.scope.lifecycleRequest(),
              UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
              proof.scope.lifecycleRequest().controlPlaneRequestId());
      var laterSource = source(proof.scope, laterRequest);

      var later =
          statusRepository.installOwner(
              laterSource,
              1L,
              initial,
              SECOND_LEASE_CORRELATION,
              "game-session-service",
              "instance-b",
              Instant.parse("2026-10-26T00:00:02Z"),
              null,
              preparation);

      assertThat(later.executorFence()).isGreaterThan(initial.executorFence());
      assertThat(later.regionEpoch()).isEqualTo(1L);
      assertThat(later.lastCommittedTickId()).isEqualTo(-1L);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT lifecycle_request_bytes FROM game_session_region_runtime_status"
                          + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                      proof.scope.tenantId(),
                      proof.scope.gameInstanceId(),
                      proof.scope.regionId())
                  .get("lifecycle_request_bytes", byte[].class))
          .containsExactly(proof.scope.lifecycleRequest().canonicalBytes());
      assertThat(statusRepository.find(laterSource)).contains(later);

      var changedTargetSelector =
          source(
              proof.scope,
              lifecycleRequest(
                  laterRequest, laterRequest.readRequestId(), "different-control-plane-request"));
      assertThatThrownBy(() -> statusRepository.find(changedTargetSelector))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() ->
              statusRepository.installOwner(
                  changedTargetSelector,
                  later.regionEpoch(),
                  later,
                  "c".repeat(64),
                  "game-session-service",
                  "instance-c",
                  Instant.parse("2026-10-26T00:00:03Z"),
                  null,
                  preparation))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(laterSource)).contains(later);
    }
  }

  @Test
  void sameRegionInDifferentGameInstancesHasDistinctPersistedOwnerTags() {
    var first =
        repository.installOwner(
            source,
            1L,
            null,
            FIRST_LEASE_CORRELATION,
            "game-session-service",
            "instance-a",
            Instant.parse("2026-10-26T00:00:01Z"));
    var otherGameSource = source(OTHER_GAME_INSTANCE_ID, CAPTURE_ID);
    var otherGame =
        repository.installOwner(
            otherGameSource,
            1L,
            null,
            SECOND_LEASE_CORRELATION,
            "game-session-service",
            "instance-a",
            Instant.parse("2026-10-26T00:00:02Z"));

    assertThat(first.regionId()).isEqualTo(otherGame.regionId());
    assertThat(first.tenantRegionTag()).isNotEqualTo(otherGame.tenantRegionTag());
    assertThat(repository.find(source)).contains(first);
    assertThat(repository.find(otherGameSource)).contains(otherGame);
  }

  @Test
  void replacementWithoutTimelinePreparationRefusesBeforeDatabaseAccess() {
    var prior =
        repository.installOwner(
            source,
            1L,
            null,
            FIRST_LEASE_CORRELATION,
            "game-session-service",
            "instance-prior",
            Instant.parse("2026-10-26T00:00:01Z"));
    long sequenceBefore = fenceSequenceValue();
    var connectionAcquisitions = new AtomicInteger();
    var refuseConnectionAcquisition =
        new ConnectionProvider() {
          @Override
          public Connection acquire() {
            connectionAcquisitions.incrementAndGet();
            throw new DataAccessException("Unexpected connection acquisition before refusal");
          }

          @Override
          public void release(Connection connection) {
            throw new AssertionError("No connection can be released when acquisition is refused");
          }
        };
    var failingRepository =
        new CanonicalGameplayRegionRuntimeStatusRepository(
            DSL.using(dsl.configuration().derive(refuseConnectionAcquisition)));
    assertThatThrownBy(() ->
            failingRepository.installOwner(
                source,
                1L,
                prior,
                SECOND_LEASE_CORRELATION,
                "game-session-service",
                "instance-failure",
                Instant.parse("2026-10-26T00:00:02Z")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Canonical Game Session region ownership is unavailable");
    assertThat(connectionAcquisitions).hasValue(0);
    assertThat(repository.find(source)).contains(prior);
    assertThat(fenceSequenceValue()).isEqualTo(sequenceBefore);
  }

  @Test
  void databaseFailureDoesNotCountAsAReplacementRefusal() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      var preparation = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
      var failOwnerRead =
          new DefaultExecuteListener() {
            @Override
            public void executeStart(ExecuteContext context) {
              String statement = context.sql();
              if (statement != null
                  && statement.contains("game_session_region_runtime_status")
                  && statement.contains("FOR UPDATE")) {
                throw new DataAccessException("Injected owner-row database failure");
              }
            }
          };
      var failingRepository =
          new CanonicalGameplayRegionRuntimeStatusRepository(
              DSL.using(
                  proof
                      .sql
                      .configuration()
                      .derive(new DefaultExecuteListenerProvider(failOwnerRead))));
      assertThatThrownBy(() ->
              failingRepository.installOwner(
                  proof.scope,
                  1L,
                  proof.prior,
                  SECOND_LEASE_CORRELATION,
                  "game-session-service",
                  "instance-failure",
                  Instant.parse("2026-10-26T00:00:02Z"),
                  null,
                  preparation))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region ownership is unavailable")
          .hasRootCauseMessage("Injected owner-row database failure");
      assertThat(statusRepository.find(proof.scope)).contains(proof.prior);
    }
  }

  @Test
  void concurrentNewGrantsFromOnePriorOwnerInstallOnlyOneNewFence() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var prior = proof.prior;
      var preparation =
          new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql)
              .findTimelinePreparation(proof.scope)
              .orElseThrow();
      long sequenceBefore = fenceSequenceValue(proof.sql);
      var firstLocked = new java.util.concurrent.CompletableFuture<Integer>();
      var releaseFirst = new CountDownLatch(1);
      var firstLockObserver =
          new DefaultExecuteListener() {
            @Override
            public void executeEnd(ExecuteContext context) {
              String sql = context.sql();
              if (sql == null
                  || !sql.contains("FROM game_session_region_runtime_status")
                  || !sql.endsWith("FOR UPDATE")) return;
              try {
                int pid =
                    context.connection().unwrap(org.postgresql.PGConnection.class).getBackendPID();
                firstLocked.complete(pid);
                assertThat(releaseFirst.await(8, TimeUnit.SECONDS)).isTrue();
              } catch (java.sql.SQLException failed) {
                throw new AssertionError("Could not identify first replacement backend", failed);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(
                    "First replacement interrupted at its SQL lock", interrupted);
              }
            }
          };
      var workerDataSource = new DriverManagerDataSource();
      workerDataSource.setDriverClassName(postgresContainer().getDriverClassName());
      String jdbcUrl = postgresContainer().getJdbcUrl();
      workerDataSource.setUrl(
          jdbcUrl
              + (jdbcUrl.contains("?") ? "&" : "?")
              + "currentSchema="
              + proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class)
              + "&connectTimeout=3&socketTimeout=30");
      workerDataSource.setUsername(postgresContainer().getUsername());
      workerDataSource.setPassword(postgresContainer().getPassword());
      var workerDsl = DSL.using(workerDataSource, SQLDialect.POSTGRES);
      var firstRepository =
          new CanonicalGameplayRegionRuntimeStatusRepository(
              DSL.using(
                  workerDsl
                      .configuration()
                      .derive(new DefaultExecuteListenerProvider(firstLockObserver))));
      var secondRepository = new CanonicalGameplayRegionRuntimeStatusRepository(workerDsl);

      try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
        var first =
            executor.submit(() ->
                installAfterBarrierWithPreparation(
                    firstRepository,
                    proof.scope,
                    prior,
                    preparation,
                    "e".repeat(64),
                    "instance-a",
                    new CountDownLatch(1),
                    new CountDownLatch(0)));
        Future<net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus>
            second;
        try {
          int firstPid = firstLocked.get(5, TimeUnit.SECONDS);
          second =
              executor.submit(() ->
                  installAfterBarrierWithPreparation(
                      secondRepository,
                      proof.scope,
                      prior,
                      preparation,
                      "f".repeat(64),
                      "instance-b",
                      new CountDownLatch(1),
                      new CountDownLatch(0)));
          assertDatabaseWaitsFor(proof.sql, firstPid);
          assertThat(second.isDone()).isFalse();
        } finally {
          releaseFirst.countDown();
        }
        var firstResult = first.get(10, TimeUnit.SECONDS);
        var secondResult = second.get(10, TimeUnit.SECONDS);
        assertThat(firstResult).isNotNull();
        assertThat(secondResult).isNull();

        var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
        var committed = statusRepository.find(proof.scope).orElseThrow();
        assertThat(committed.executorFence()).isGreaterThan(prior.executorFence());
        assertThat(committed.regionEpoch()).isEqualTo(prior.regionEpoch());
        assertThat(fenceSequenceValue(proof.sql)).isEqualTo(sequenceBefore + 1L);
        assertThat(committed).isEqualTo(firstResult);
        assertThat(committed.lastCommittedTickId()).isEqualTo(prior.lastCommittedTickId());
        assertThat(committed.lastCommittedTickBatchId())
            .isEqualTo(prior.lastCommittedTickBatchId());
        var installedMarker = statusRepository.findTimelinePreparation(proof.scope).orElseThrow();
        assertThat(installedMarker.leaseTokenCorrelation())
            .isEqualTo(committed.leaseTokenCorrelation());
        assertThat(installedMarker.executorFence()).isEqualTo(committed.executorFence());

        var currentGrantRetry =
            statusRepository.installOwner(
                proof.scope,
                committed.regionEpoch(),
                prior,
                committed.leaseTokenCorrelation(),
                committed.ownerService(),
                committed.ownerInstanceId(),
                Instant.parse("2026-10-26T00:00:03Z"),
                null,
                installedMarker);
        assertThat(currentGrantRetry).isEqualTo(committed);
        assertThat(fenceSequenceValue(proof.sql)).isEqualTo(sequenceBefore + 1L);
      }
    }
  }

  private static long fenceSequenceValue(DSLContext context) {
    return context
        .fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
        .get(0, Long.class);
  }

  private static net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus
      installAfterBarrierWithPreparation(
          CanonicalGameplayRegionRuntimeStatusRepository workerRepository,
          CanonicalGameplayRegionRuntimeStatusRepository.Source source,
          net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus prior,
          CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
          String correlation,
          String ownerInstanceId,
          CountDownLatch ready,
          CountDownLatch start)
          throws InterruptedException {
    ready.countDown();
    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
    try {
      return workerRepository.installOwner(
          source,
          1L,
          prior,
          correlation,
          "game-session-service",
          ownerInstanceId,
          Instant.parse("2026-10-26T00:00:02Z"),
          null,
          preparation);
    } catch (IllegalStateException failure) {
      if (failure.getCause()
          instanceof
          CanonicalGameplayRegionRuntimeStatusRepository.ExistingOwnerReplacementRefused) {
        return null;
      }
      throw failure;
    }
  }
}
