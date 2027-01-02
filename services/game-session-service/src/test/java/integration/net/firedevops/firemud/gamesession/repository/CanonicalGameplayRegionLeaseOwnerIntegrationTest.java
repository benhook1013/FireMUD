package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisCommand;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.entity.CanonicalPlayerCreatedRuntimeReferenceEvidence;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.testing.AuthoringFixtures;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPlayerCreatedRuntimeReferenceServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorOrigin;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorRuntimeReferenceRequest;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorRuntimeReferenceResponse;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceResponse;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRef;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPlayerCreatedRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Controlled source protocol proof; fixture World evidence is not production activation proof. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayRegionLeaseOwnerIntegrationTest {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final int REDIS_PORT = 6379;
  private static final UUID TRANSITION_ID = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee");
  private static final UUID ACCOUNT_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID CHARACTER_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
  private static final UUID CANONICAL_REGION_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID OPERATIONAL_REGION_ID =
      UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final Instant NOW = Instant.parse("2026-10-26T00:00:00Z");
  private static final String ENTITY_CLIENT_PEER =
      "spiffe://firemud/ns/firemud/sa/game-session-service";
  private static final String ENTITY_SERVER_PEER =
      "spiffe://firemud/ns/firemud/sa/entity-management-service";

  @TempDir static Path pkiDirectory;
  private static LoopbackMtlsTestPki.Pki pki;

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(REDIS_PORT);

  @BeforeAll
  static void certificates() throws Exception {
    pki =
        LoopbackMtlsTestPki.create(
            pkiDirectory,
            "Region member order test CA",
            new LoopbackMtlsTestPki.IdentitySpec("client", ENTITY_CLIENT_PEER, false),
            new LoopbackMtlsTestPki.IdentitySpec("entity-server", ENTITY_SERVER_PEER, true));
  }

  @Test
  void transferredOriginalCurrentOwnerCheckAllowsCommittedTicksButRejectsPauseOrReplacement() {
    UUID tenant = UUID.fromString("33333333-3333-4333-8333-333333333333");
    UUID gameInstance = UUID.fromString("44444444-4444-4444-8444-444444444444");
    UUID namespace = UUID.fromString("77777777-7777-4777-8777-777777777777");
    UUID capture = UUID.fromString("88888888-8888-4888-8888-888888888888");
    var request =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.fromString("99999999-9999-4999-8999-999999999999"),
            "test",
            tenant,
            "test-world",
            gameInstance,
            namespace,
            "SHARED",
            true,
            "transferred-original-current-status",
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            "sha256:" + "3".repeat(64));
    var source =
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            tenant,
            gameInstance,
            CANONICAL_REGION_ID,
            OPERATIONAL_REGION_ID,
            7L,
            12L,
            request,
            capture,
            "4".repeat(64),
            "sha256:" + "5".repeat(64));
    var installed =
        currentOwnerStatus(
            source, 9L, BigInteger.valueOf(11L), "6".repeat(64), false, "batch-20", 20L);
    var successorAdvanced =
        currentOwnerStatus(
            source, 9L, BigInteger.valueOf(11L), "6".repeat(64), false, "batch-21", 21L);

    assertThat(
            catchThrowable(() ->
                CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
                    source, installed, successorAdvanced)))
        .isNull();
    // Installed-grant retention uses the same owner proof with the latest committed tick as floor.
    assertThat(
            CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                installed, successorAdvanced))
        .isTrue();
    assertThat(
            CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                successorAdvanced, installed))
        .isFalse();
    assertThat(
            CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                successorAdvanced,
                currentOwnerStatus(
                    source, 9L, BigInteger.valueOf(11L), "6".repeat(64), false, "other-21", 21L)))
        .isFalse();
    assertThat(
            CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                successorAdvanced,
                currentOwnerStatus(
                    source, 9L, BigInteger.valueOf(11L), "7".repeat(64), false, "batch-22", 22L)))
        .isFalse();
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
                source,
                installed,
                currentOwnerStatus(
                    source, 9L, BigInteger.valueOf(11L), "6".repeat(64), true, "batch-21", 21L)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
                source,
                installed,
                currentOwnerStatus(
                    source, 9L, BigInteger.valueOf(12L), "6".repeat(64), false, "batch-21", 21L)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
                source,
                installed,
                currentOwnerStatus(
                    source, 10L, BigInteger.valueOf(11L), "6".repeat(64), false, "batch-21", 21L)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
                source,
                installed,
                currentOwnerStatus(
                    source, 9L, BigInteger.valueOf(11L), "7".repeat(64), false, "batch-21", 21L)))
        .isInstanceOf(IllegalStateException.class);
  }

  private static CanonicalGameplayRegionRuntimeStatus currentOwnerStatus(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long regionEpoch,
      BigInteger executorFence,
      String leaseCorrelation,
      boolean paused,
      String tickBatchId,
      long tickId) {
    return new CanonicalGameplayRegionRuntimeStatus(
        source.tenantId(),
        source.gameInstanceId(),
        source.canonicalRegionId(),
        source.regionId(),
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId()),
        source.lifecycleEpoch(),
        source.lifecycleRowVersion(),
        source.lifecycleRequest(),
        source.captureId(),
        source.graphSha256(),
        source.preparationInputDigest(),
        regionEpoch,
        executorFence,
        leaseCorrelation,
        "game-session-service",
        "successor-instance",
        paused,
        tickBatchId,
        tickId,
        NOW);
  }

  @Test
  void transferInstallationIncarnationReadReturnsByFrozenDeadlineWhenSourceStalls()
      throws Exception {
    // The resource budget uses a real monotonic deadline. Leave time for worker startup while
    // keeping the source unreleased until after the original caller has timed out.
    long suppliedMillis = 2_500L;
    WorldFixture world = WorldFixture.open();
    var operationClock = Clock.fixed(NOW, ZoneOffset.UTC);
    var blockedSource = new BlockingStableIncarnationSource();
    var owner =
        org.mockito.Mockito.spy(
            new CanonicalGameplayRegionLeaseOwner(
                mock(CanonicalGameplayBindingInventoryRepository.class),
                mock(CanonicalGameplayRegionRuntimeStatusRepository.class),
                mock(CanonicalGameplayRegionLeaseRedisOwner.class),
                blockedSource,
                world.resolver(),
                runtimeIdentity("stalled-incarnation"),
                Duration.ofSeconds(30),
                operationClock));
    var source = source(world.originalEvidence());
    long deadline = operationClock.millis() + suppliedMillis;
    var transferOwner = mock(CanonicalGameplayRegionOwnerTransferCoordinator.class);
    var effectiveCutoff = new AtomicReference<Deadline>();
    var physicalRelease = new AtomicReference<CompletableFuture<?>>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              CanonicalGameplayOriginalNewCapacityExecutionBudget budget =
                  invocation.getArgument(0);
              effectiveCutoff.set(budget.operationDeadline());
              physicalRelease.set(
                  (CompletableFuture<?>)
                      org.springframework.test.util.ReflectionTestUtils.getField(
                          budget, "physicallyReleased"));
              return invocation.callRealMethod();
            })
        .when(owner)
        .readInstallationIncarnation(
            org.mockito.ArgumentMatchers.any(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
            org.mockito.ArgumentMatchers.same(source));
    record ReadOutcome(Throwable failure, Deadline latestCutoff, Deadline returnedAt) {}
    var read = new CompletableFuture<ReadOutcome>();
    var caller =
        Thread.ofVirtual()
            .start(() -> {
              Deadline latestCutoff = Deadline.after(suppliedMillis + 100L, TimeUnit.MILLISECONDS);
              Throwable failure =
                  catchThrowable(
                      () -> owner.readInstallationIncarnation(transferOwner, deadline, source));
              read.complete(
                  new ReadOutcome(failure, latestCutoff, Deadline.after(0, TimeUnit.NANOSECONDS)));
            });
    var permits =
        (java.util.concurrent.Semaphore)
            org.springframework.test.util.ReflectionTestUtils.getField(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "BACKGROUND_OPERATIONS");
    int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    try (AutoCloseable drain =
        () -> {
          blockedSource.release.countDown();
          assertThat(caller.join(Duration.ofSeconds(5))).as("stalled read caller exited").isTrue();
          // The caller may time out before its budget worker reaches the observed read.
          assertThat(permits.tryAcquire(slots, 5, TimeUnit.SECONDS))
              .as("all background permits returned after the caller exited")
              .isTrue();
          permits.release(slots);
          if (blockedSource.entered.getCount() == 0L) {
            assertThat(blockedSource.exited.await(2, TimeUnit.SECONDS)).isTrue();
            physicalRelease.get().get(5, TimeUnit.SECONDS);
          }
        }) {
      assertThat(blockedSource.entered.await(4, TimeUnit.SECONDS)).isTrue();
      // The source ignores interruption, so this longer wait is only a test watchdog.
      var outcome = read.get(4, TimeUnit.SECONDS);
      assertThat(blockedSource.exited.getCount()).isEqualTo(1L);
      assertThat(physicalRelease.get()).isNotNull().isNotDone();
      assertThat(permits.availablePermits()).isEqualTo(slots - 1);
      assertThat(outcome.failure())
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity execution budget is unavailable");
      Deadline cutoff = effectiveCutoff.get();
      assertThat(cutoff).isNotNull().isLessThanOrEqualTo(outcome.latestCutoff());
      assertThat(blockedSource.enteredAt).isNotNull().isLessThanOrEqualTo(cutoff);
      assertThat(outcome.returnedAt())
          .as("caller returns by the effective cutoff plus JVM scheduling allowance")
          .isLessThanOrEqualTo(cutoff.offset(250, TimeUnit.MILLISECONDS));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "provisional source changed: {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void transferAwareFirstOwnerRequiresCurrentSourceAndCommitsWithTimeline(boolean sourceChanged)
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var independent = schema.dsl();
      var observedTimelineWrite = new AtomicBoolean();
      var timelineWriteObserver =
          new org.jooq.impl.DefaultExecuteListener() {
            @Override
            public void executeStart(org.jooq.ExecuteContext context) {
              String sql = context.sql();
              var query = context.query();
              if (sql == null
                  || !sql.startsWith("UPDATE game_session_region_timeline_preparation SET phase =")
                  || query == null
                  || !"INSTALLED".equals(query.getBindValues().getFirst())) {
                return;
              }
              var snapshot =
                  independent.fetchSingle(
                      "SELECT EXISTS (SELECT 1 FROM game_session_region_runtime_status)"
                          + " AS owner_visible, phase FROM game_session_region_timeline_preparation"
                          + " WHERE transition_id = ?",
                      TRANSITION_ID);
              assertThat(snapshot.get("owner_visible", Boolean.class)).isFalse();
              assertThat(snapshot.get("phase", String.class)).isEqualTo("REDIS_INITIALIZED");
              observedTimelineWrite.set(true);
            }
          };
      var dsl =
          DSL.using(
              independent
                  .configuration()
                  .derive(new org.jooq.impl.DefaultExecuteListenerProvider(timelineWriteObserver)));
      var status = new CanonicalGameplayRegionRuntimeStatusRepository(dsl);
      var world = WorldFixture.open();
      var source = source(world.originalEvidence());
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.readRegionTransferOriginal(TRANSITION_ID, null))
          .thenReturn(
              new CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation(
                  null, null));
      var installationSourceChecks = new java.util.concurrent.atomic.AtomicInteger();
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(2);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(Clock.class),
              org.mockito.ArgumentMatchers.any(OperationDeadline.class),
              org.mockito.ArgumentMatchers.any());
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      org.mockito.Mockito.doAnswer(
              invocation -> {
                // The claim succeeds. The owner transaction must independently check that the
                // provisional source retained by that claim still qualifies.
                if (installationSourceChecks.incrementAndGet() == 2 && sourceChanged) {
                  throw new IllegalStateException("Provisional source changed before owner write");
                }
                return null;
              })
          .when(inventory)
          .requireCurrentInitialTimelineBinding(
              org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.same(evidence));
      var clock = Clock.systemUTC();
      var tags = new CanonicalGameplayTenantGameplayTagRepository(dsl, "test", 1);
      var transfer =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              dsl,
              clock,
              new CanonicalGameplayRegionOwnerTransferRepository(dsl, clock, tags),
              new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                  dsl, redis.ownerClient(), redis.catalog(), clock, tags),
              mock(CanonicalGameplayProtectedIncarnationReceiver.class));
      var owner =
          ownerWithLiveClock(
              inventory,
              status,
              redis.owner(),
              world,
              "transfer-aware-first-owner",
              new ControlledStableIncarnationSource());
      if (sourceChanged) {
        assertThatThrownBy(() ->
                owner.installForTransition(
                    null, TRANSITION_ID, world.request(), transfer, clock.millis() + 5_000L))
            .isInstanceOf(IllegalStateException.class);
        assertThat(status.find(source)).isEmpty();
        assertThat(status.findTimelinePreparation(source).orElseThrow().phase())
            .isEqualTo(
                CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase
                    .REDIS_INITIALIZED);
      } else {
        owner.installForTransition(
            null, TRANSITION_ID, world.request(), transfer, clock.millis() + 5_000L);
        assertThat(observedTimelineWrite).isTrue();
        var committedOwner = status.find(source).orElseThrow();
        var committedTimeline = status.findTimelinePreparation(source).orElseThrow();
        assertThat(committedTimeline.phase())
            .isEqualTo(
                CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
        assertThat(status.hasExactInstalledTimeline(committedTimeline, committedOwner)).isTrue();
        assertThat(
                independent
                    .fetchSingle(
                        """
                        SELECT owner.xmin = marker.xmin AS same_transaction
                        FROM game_session_region_runtime_status owner
                        JOIN game_session_region_timeline_preparation marker
                          USING (tenant_id, game_instance_id, region_id)
                        WHERE marker.initialization_operation_id = ?
                          AND owner.tenant_id = ? AND owner.game_instance_id = ? AND owner.region_id = ?
                        """,
                        committedTimeline.operationId(),
                        source.tenantId(),
                        source.gameInstanceId(),
                        source.regionId())
                    .get("same_transaction", Boolean.class))
            .isTrue();
      }
      assertThat(installationSourceChecks).hasValue(2);
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void finiteInstallationDeadlineRequiresAnAdmittedOwner() throws Exception {
    WorldFixture worldFixture = WorldFixture.open();
    var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
    var status = mock(CanonicalGameplayRegionRuntimeStatusRepository.class);
    var redis = mock(CanonicalGameplayRegionLeaseRedisOwner.class);
    var incarnation = mock(CanonicalGameplayRegionIncarnationSource.class);
    var world = mock(CanonicalInitialPlayerLocationRegionResolver.class);
    var owner =
        new CanonicalGameplayRegionLeaseOwner(
            inventory,
            status,
            redis,
            incarnation,
            world,
            runtimeIdentity("finite-cutoff-without-owner"),
            Duration.ofSeconds(30),
            Clock.fixed(NOW, ZoneOffset.UTC));
    assertThatThrownBy(() ->
            owner.installForTransition(
                null, TRANSITION_ID, worldFixture.request(), null, NOW.toEpochMilli() + 1000))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Canonical Game Session region owner requires current exact assignment and lease evidence");
    org.mockito.Mockito.verifyNoInteractions(inventory, status, redis, incarnation, world);
  }

  @org.junit.jupiter.params.ParameterizedTest(
      name = "initialization interrupted before SQL install: {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void composesLeaseInstallRevalidationHandoffAndFailClosedSourceChanges(boolean recoveryDrift)
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    var schema = newTestSchema();
    var dataSource = new ControlledConnectionFailureDataSource(schema.dataSource());
    DSLContext dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(dsl);

    try (RedisFixture redis = RedisFixture.open()) {
      var redisOwner = org.mockito.Mockito.spy(redis.owner());
      WorldFixture world = WorldFixture.open();
      ControlledStableIncarnationSource incarnationSource = new ControlledStableIncarnationSource();
      var bindingEvidence = provisionalEvidence(world.request());
      var bindingInventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(bindingInventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(bindingEvidence);
      // Inventory is controlled in this component fixture. Actual transfer SQL still proves
      // there are no pending executions; populated transfer coverage lives in the handoff suite.
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(2);
                return read.apply(bindingInventory);
              })
          .when(bindingInventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(Clock.class),
              org.mockito.ArgumentMatchers.any(OperationDeadline.class),
              org.mockito.ArgumentMatchers.any());
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(bindingInventory);
              })
          .when(bindingInventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var transferCandidate = mock(CanonicalGameplayOriginalNewCandidate.class);
      when(bindingInventory.readRegionTransferOriginalCandidate(TRANSITION_ID, bindingEvidence))
          .thenReturn(transferCandidate);
      var provisional =
          new CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation(
              null, null);
      when(bindingInventory.readRegionTransferOriginal(TRANSITION_ID, null))
          .thenReturn(provisional);
      when(bindingInventory.readRegionTransferOriginal(TRANSITION_ID, transferCandidate))
          .thenReturn(provisional);
      var transferClock = Clock.systemUTC();
      var transferTags = new CanonicalGameplayTenantGameplayTagRepository(dsl, "test", 1);
      var transfers =
          new CanonicalGameplayRegionOwnerTransferRepository(dsl, transferClock, transferTags);
      var transfer =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              dsl,
              transferClock,
              transfers,
              new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                  dsl, redis.ownerClient(), redis.catalog(), transferClock, transferTags),
              mock(CanonicalGameplayProtectedIncarnationReceiver.class));

      var firstOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-a",
              incarnationSource);
      var qualifiedSource = source(world.originalEvidence());
      byte[] redisKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  qualifiedSource.tenantId(),
                  qualifiedSource.gameInstanceId(),
                  qualifiedSource.regionId()));
      String initialMetaKey =
          CanonicalGameplayRegionRedisKeys.meta(
              qualifiedSource.tenantId(),
              qualifiedSource.gameInstanceId(),
              qualifiedSource.regionId());

      try {
        TransactionSynchronizationManager.initSynchronization();
        assertThatThrownBy(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clearSynchronization();
      }
      assertThat(redis.admin().type(redisKey)).isEqualTo("none");
      assertThat(statusRepository.find(qualifiedSource)).isEmpty();

      var wrongTargetInventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      var wrongTargetEvidence =
          provisionalEvidence(
              world.request(),
              UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
              BigInteger.ONE);
      when(wrongTargetInventory.readProvisionalCasEvidence(TRANSITION_ID))
          .thenReturn(wrongTargetEvidence);
      var wrongTargetOwner =
          ownerWithLiveClock(
              wrongTargetInventory,
              statusRepository,
              redisOwner,
              world,
              "wrong-target",
              incarnationSource);
      assertThatThrownBy(
              () -> wrongTargetOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(redis.admin().type(redisKey)).isEqualTo("none");
      assertThat(statusRepository.find(qualifiedSource)).isEmpty();

      var wrongEpochInventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      var wrongEpochEvidence =
          provisionalEvidence(world.request(), qualifiedSource.tenantId(), BigInteger.TWO);
      when(wrongEpochInventory.readProvisionalCasEvidence(TRANSITION_ID))
          .thenReturn(wrongEpochEvidence);
      var wrongEpochOwner =
          ownerWithLiveClock(
              wrongEpochInventory,
              statusRepository,
              redisOwner,
              world,
              "wrong-epoch",
              incarnationSource);
      assertThatThrownBy(() -> wrongEpochOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(redis.admin().type(redisKey)).isEqualTo("none");
      assertThat(statusRepository.find(qualifiedSource)).isEmpty();

      var unavailableIncarnationOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "unavailable-incarnation",
              CanonicalGameplayRegionIncarnationSource.unavailable());
      assertThatThrownBy(() ->
              unavailableIncarnationOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(redis.admin().type(redisKey)).isEqualTo("none");
      assertThat(statusRepository.find(qualifiedSource)).isEmpty();

      try {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatThrownBy(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
      assertThat(redis.admin().type(redisKey)).isEqualTo("none");
      assertThat(statusRepository.find(qualifiedSource)).isEmpty();

      if (recoveryDrift) {
        // Reads one and two are the initial source read and the new pre-claim revalidation; read
        // three runs after EVALSHA, where this case exercises recovery-evidence drift.
        world.setAfterRead(3, incarnationSource::changeRecoveryEvidence);
        Throwable recoveryDriftFailure =
            catchThrowable(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()));
        assertThat(recoveryDriftFailure).isInstanceOf(IllegalStateException.class);
        assertThat(statusRepository.find(qualifiedSource)).isEmpty();
        Record retainedPreparation =
            dsl.fetchOne(
                "SELECT * FROM game_session_region_timeline_preparation WHERE transition_id = ?",
                TRANSITION_ID);
        assertThat(retainedPreparation)
            .as(
                "Timeline preparation must precede recovery drift; original failure: %s",
                recoveryDriftFailure.getCause())
            .isNotNull();
        assertThat(retainedPreparation.get("phase", String.class)).isEqualTo("REDIS_INITIALIZED");
        assertThat(redis.admin().hlen(ascii(initialMetaKey))).isEqualTo(5L);
        assertThat(redis.admin().pttl(ascii(initialMetaKey))).isEqualTo(-1L);
        world.resetReads();
        incarnationSource.restoreRecoveryEvidence();
        assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();
        assertThatThrownBy(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(redis.admin().type(redisKey)).isEqualTo("none");
        assertThat(statusRepository.find(qualifiedSource)).isEmpty();
        assertThat(
                dsl.fetchOne(
                    "SELECT * FROM game_session_region_timeline_preparation WHERE transition_id = ?",
                    TRANSITION_ID))
            .isEqualTo(retainedPreparation);
        return;
      }

      var loseFirstCompletion = new java.util.concurrent.atomic.AtomicBoolean(true);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                invocation.callRealMethod();
                if (statusRepository.find(qualifiedSource).isPresent()
                    && loseFirstCompletion.getAndSet(false)) {
                  throw new IllegalStateException("controlled lost first installation completion");
                }
                return null;
              })
          .when(redisOwner)
          .requireCurrent(org.mockito.ArgumentMatchers.any());
      assertThatThrownBy(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      byte[] leaseTokenAfterLostCompletion = redis.admin().get(redisKey);
      long leaseExpiryAfterLostCompletion = redis.admin().pexpiretime(redisKey);
      assertThat(leaseTokenAfterLostCompletion).isNotNull();
      assertThat(leaseExpiryAfterLostCompletion).isPositive();
      var retainedFirstOwner = statusRepository.find(qualifiedSource).orElseThrow();
      var retainedPreparation =
          statusRepository.findTimelinePreparation(qualifiedSource).orElseThrow();
      assertThat(retainedPreparation.phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
      UUID initialTimelineOperationId = retainedPreparation.operationId();
      String initialTimelineSourceDigest = retainedPreparation.sourceDigest();
      incarnationSource.changeStorageGeneration("changed-before-lost-completion-retry");
      assertThatThrownBy(() -> firstOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(qualifiedSource).orElseThrow())
          .isEqualTo(retainedFirstOwner);
      incarnationSource.restoreStorageGeneration();
      var firstInstallation = firstOwner.installForTransition(TRANSITION_ID, world.request());
      assertThat(redis.admin().get(redisKey)).containsExactly(leaseTokenAfterLostCompletion);
      assertThat(redis.admin().pexpiretime(redisKey)).isEqualTo(leaseExpiryAfterLostCompletion);
      assertThat(statusRepository.find(qualifiedSource).orElseThrow())
          .isEqualTo(retainedFirstOwner);
      var firstStatus = statusRepository.find(qualifiedSource).orElseThrow();
      assertThat(firstStatus.regionEpoch()).isEqualTo(1L);
      assertThat(firstStatus.lifecycleEpoch()).isEqualTo(7L);
      assertThat(firstStatus.lastCommittedTickId()).isEqualTo(-1L);
      assertThat(redis.admin().hlen(ascii(initialMetaKey))).isEqualTo(5L);
      assertThat(redis.admin().pttl(ascii(initialMetaKey))).isEqualTo(-1L);
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("region_epoch")))
          .containsExactly(ascii("1"));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_id")))
          .containsExactly(ascii("-1"));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_state")))
          .containsExactly(ascii("APPLIED"));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_operation_id")))
          .containsExactly(ascii(initialTimelineOperationId.toString()));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_source_digest")))
          .containsExactly(ascii(initialTimelineSourceDigest));

      var preparation = statusRepository.findTimelinePreparation(qualifiedSource).orElseThrow();
      byte[] initialLeaseValue = redis.admin().get(redisKey);
      assertThat(redis.admin().hdel(ascii(initialMetaKey), ascii("current_tick_id"))).isEqualTo(1L);
      assertThatThrownBy(() ->
              initializeTimelineWithoutCreationPermission(redisOwner, preparation, "instance-a"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable")
          .satisfies(failure -> assertThat(failure.getCause()).isNull());
      assertThatThrownBy(
              () -> redisOwner.verifyInitializedTimeline(firstInstallation.grant, preparation))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable")
          .satisfies(failure -> assertThat(failure.getCause()).isNull());
      assertThat(redis.admin().hlen(ascii(initialMetaKey))).isEqualTo(4L);
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_id"))).isNull();
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("region_epoch")))
          .containsExactly(ascii("1"));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_state")))
          .containsExactly(ascii("APPLIED"));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_operation_id")))
          .containsExactly(ascii(initialTimelineOperationId.toString()));
      assertThat(redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_source_digest")))
          .containsExactly(ascii(initialTimelineSourceDigest));
      assertThat(redis.admin().get(redisKey)).containsExactly(initialLeaseValue);
      assertThat(redis.admin().pttl(redisKey)).isPositive();

      redis.admin().hset(ascii(initialMetaKey), ascii("current_tick_id"), ascii("42"));
      for (String inFlight : List.of("STAGED", "RESOLVING")) {
        redis.admin().hset(ascii(initialMetaKey), ascii("current_tick_state"), ascii(inFlight));
        byte[] before = redis.admin().dump(ascii(initialMetaKey));
        redisOwner.verifyInitializedTimeline(firstInstallation.grant, preparation, 42L);
        redisOwner.verifyInitializedTimeline(firstInstallation.grant, preparation, 41L);
        assertThat(redis.admin().dump(ascii(initialMetaKey))).containsExactly(before);
      }
      redis.admin().hset(ascii(initialMetaKey), ascii("current_tick_state"), ascii("APPLIED"));
      redis.admin().hset(ascii(initialMetaKey), ascii("current_tick_terminal_at_ms"), ascii("1"));
      redisOwner.verifyInitializedTimeline(firstInstallation.grant, preparation, 42L);
      redis.admin().hdel(ascii(initialMetaKey), ascii("current_tick_terminal_at_ms"));
      redis.admin().hset(ascii(initialMetaKey), ascii("current_tick_id"), ascii("-1"));
      redisOwner.verifyInitializedTimeline(firstInstallation.grant, preparation);

      var currentIncarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(qualifiedSource));
      Record preparationRow =
          dsl.fetchOne(
              "SELECT * FROM game_session_region_timeline_preparation WHERE transition_id = ?",
              TRANSITION_ID);
      assertThat(preparationRow).isNotNull();
      assertThat(preparationRow.get("phase", String.class)).isEqualTo("INSTALLED");
      assertThat(preparationRow.get("initialization_operation_id", UUID.class))
          .isEqualTo(initialTimelineOperationId);
      assertThat(preparationRow.get("preparation_digest", String.class))
          .isEqualTo(initialTimelineSourceDigest);
      assertThat(preparationRow.get("stable_incarnation_scope_bytes", byte[].class))
          .containsExactly(currentIncarnation.scopeBytes());
      assertThat(preparationRow.get("stable_incarnation_source_bytes", byte[].class))
          .containsExactly(currentIncarnation.stableCanonicalBytes());
      assertThat(preparationRow.get("stable_incarnation_qualification_bytes", byte[].class))
          .containsExactly(
              currentIncarnation.timelineInitializationQualification().canonicalBytes());
      Long sequenceAfterInstall = fenceSequenceValue(dsl);
      assertThat(
              statusRepository.installOwner(
                  qualifiedSource,
                  firstStatus.regionEpoch(),
                  firstStatus,
                  firstStatus.leaseTokenCorrelation(),
                  firstStatus.ownerService(),
                  firstStatus.ownerInstanceId(),
                  NOW.plusSeconds(1)))
          .isEqualTo(firstStatus);
      assertThat(fenceSequenceValue(dsl)).isEqualTo(sequenceAfterInstall);

      firstOwner.revalidateBeforeBridge(firstInstallation);
      firstOwner.revalidateBeforeBridge(firstInstallation);

      assertThat(statusRepository.find(qualifiedSource)).contains(firstStatus);
      assertThat(fenceSequenceValue(dsl)).isEqualTo(sequenceAfterInstall);
      assertThat(redis.admin().pexpire(ascii(initialMetaKey), 60_000L)).isTrue();
      assertThatThrownBy(() -> firstOwner.revalidateBeforeBridge(firstInstallation))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(qualifiedSource)).contains(firstStatus);
      assertThat(redis.admin().persist(ascii(initialMetaKey))).isTrue();

      assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();
      assertThatThrownBy(() -> firstOwner.revalidateBeforeBridge(firstInstallation))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(qualifiedSource)).contains(firstStatus);

      dsl.execute(
          "UPDATE game_session_region_runtime_status"
              + " SET last_committed_tick_batch_id = 'batch-0', last_committed_tick_id = 0"
              + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
          qualifiedSource.tenantId(),
          qualifiedSource.gameInstanceId(),
          qualifiedSource.regionId());
      redis
          .admin()
          .hset(
              ascii(
                  CanonicalGameplayRegionRedisKeys.meta(
                      qualifiedSource.tenantId(),
                      qualifiedSource.gameInstanceId(),
                      qualifiedSource.regionId())),
              java.util.Map.of(
                  ascii("current_tick_id"), ascii("0"),
                  ascii("current_tick_state"), ascii("APPLIED"),
                  ascii("current_tick_terminal_at_ms"), ascii("1792972800000")));
      var secondOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-b",
              incarnationSource);
      secondOwner.installForTransition(
          null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L);
      var secondStatus = statusRepository.find(qualifiedSource).orElseThrow();
      assertThat(secondStatus.executorFence()).isGreaterThan(firstStatus.executorFence());
      assertThat(secondStatus.regionEpoch()).isEqualTo(firstStatus.regionEpoch());
      assertThat(secondStatus.lastCommittedTickId()).isZero();
      assertThat(secondStatus.lastCommittedTickBatchId()).isEqualTo("batch-0");
      assertThat(secondStatus.ownerInstanceId()).isEqualTo("instance-b");
      assertThatThrownBy(() -> firstOwner.revalidateBeforeBridge(firstInstallation))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(qualifiedSource)).contains(secondStatus);

      dsl.execute(
          "UPDATE game_session_region_runtime_status"
              + " SET last_committed_tick_batch_id = 'batch-8', last_committed_tick_id = 8"
              + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
          qualifiedSource.tenantId(),
          qualifiedSource.gameInstanceId(),
          qualifiedSource.regionId());
      redis
          .admin()
          .hset(
              ascii(
                  CanonicalGameplayRegionRedisKeys.meta(
                      qualifiedSource.tenantId(),
                      qualifiedSource.gameInstanceId(),
                      qualifiedSource.regionId())),
              java.util.Map.of(
                  ascii("current_tick_id"), ascii("8"),
                  ascii("current_tick_state"), ascii("APPLIED"),
                  ascii("current_tick_terminal_at_ms"), ascii("1792972800000")));
      var progressed = statusRepository.find(qualifiedSource).orElseThrow();
      assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();

      var thirdOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-c",
              incarnationSource);
      var thirdInstallation =
          thirdOwner.installForTransition(
              null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L);
      var thirdStatus = statusRepository.find(qualifiedSource).orElseThrow();
      assertThat(thirdStatus.executorFence()).isGreaterThan(progressed.executorFence());
      assertThat(thirdStatus.regionEpoch()).isEqualTo(1L);
      assertThat(thirdStatus.lastCommittedTickId()).isEqualTo(8L);
      assertThat(thirdStatus.lastCommittedTickBatchId()).isEqualTo("batch-8");
      assertThat(thirdStatus.ownerInstanceId()).isEqualTo("instance-c");
      assertThat(thirdInstallation).isNotNull();

      assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();
      assertThat(redis.admin().get(redisKey)).isNull();
      Long fenceBeforeIncarnationChange = fenceSequenceValue(dsl);
      incarnationSource.changeStorageGeneration("storage-generation-2");
      var changedIncarnationOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "changed-incarnation",
              incarnationSource);
      assertThatThrownBy(() ->
              changedIncarnationOwner.installForTransition(
                  null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L))
          .isInstanceOf(IllegalStateException.class);
      assertThat(redis.admin().get(redisKey)).isNull();
      assertThat(statusRepository.find(qualifiedSource)).contains(thirdStatus);
      assertThat(fenceSequenceValue(dsl)).isEqualTo(fenceBeforeIncarnationChange);
      incarnationSource.restoreStorageGeneration();

      assertThat(redis.admin().get(redisKey)).isNull();
      WorldCanonicalInstanceLifecycleEvidence changed = changedEvidence(world.originalEvidence());
      world.replaceOnRead(2, changed);
      var fourthOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-d",
              incarnationSource);
      assertThatThrownBy(() ->
              fourthOwner.installForTransition(
                  null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L))
          .isInstanceOf(IllegalStateException.class);
      assertThat(statusRepository.find(qualifiedSource)).contains(thirdStatus);

      assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();
      world.resetReads();
      // Refuse changed World state at the final successor commit check.
      world.replaceOnRead(4, changed);
      var fifthOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-e",
              incarnationSource);
      assertThatThrownBy(() ->
              fifthOwner.installForTransition(
                  null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L))
          .isInstanceOf(IllegalStateException.class)
          .hasStackTraceContaining("CanonicalGameplayRegionLeaseOwner.requireSameSource(")
          .hasStackTraceContaining("prepareInstallationSourceCheck");
      assertThat(world.replacementReplySupplied).isTrue();
      assertThat(statusRepository.find(qualifiedSource)).contains(thirdStatus);
      redis.admin().pexpire(redisKey, 0L);

      world.resetReads();
      var ownerStatusBeforeSqlOutage = statusRepository.find(qualifiedSource).orElseThrow();
      world.setAfterRead(2, dataSource::failConnections);
      var sixthOwner =
          ownerWithLiveClock(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "instance-f",
              incarnationSource);
      Throwable sqlOutageFailure =
          catchThrowable(() ->
              sixthOwner.installForTransition(
                  null, TRANSITION_ID, world.request(), transfer, transferClock.millis() + 5_000L));
      dataSource.restoreConnections();
      assertThat(sqlOutageFailure)
          .isInstanceOf(RuntimeException.class)
          .hasRootCauseInstanceOf(SQLException.class);
      assertThat(statusRepository.find(qualifiedSource)).contains(ownerStatusBeforeSqlOutage);
      assertThat(redis.admin().type(redisKey)).isEqualTo("string");
      assertThat(redis.admin().pttl(redisKey)).isPositive();

      // Exercise the receiving repository's ordinary path with an actual, current Redis grant.
      // This does not change the service's frozen-transfer coordinator or select a new route.
      world.resetReads();
      assertThat(redis.admin().pexpire(redisKey, 0L)).isTrue();
      assertThat(redis.admin().get(redisKey)).isNull();
      assertThat(
              CanonicalGameplayRegionOwnerTransferRepository.frozen(
                  dsl,
                  qualifiedSource.tenantId(),
                  qualifiedSource.gameInstanceId(),
                  qualifiedSource.regionId()))
          .isFalse();
      var ordinaryIdentity =
          new RuntimeIdentity(
              "game-session-service",
              "instance-ordinary",
              "localhost",
              NOW,
              "controlled-test",
              "controlled-sha",
              "controlled-image");
      long retainedEpoch = ownerStatusBeforeSqlOutage.regionEpoch();
      var ordinaryGrant =
          redisOwner.acquire(
              qualifiedSource, retainedEpoch, Duration.ofSeconds(30), ordinaryIdentity);
      redisOwner.requireGrantScope(ordinaryGrant, qualifiedSource, retainedEpoch, ordinaryIdentity);
      redisOwner.requireCurrent(ordinaryGrant);
      redisOwner.verifyInitializedTimeline(ordinaryGrant, preparation);
      var ordinarySuccessor =
          statusRepository.installOwner(
              qualifiedSource,
              retainedEpoch,
              ownerStatusBeforeSqlOutage,
              ordinaryGrant.tokenCorrelation(),
              ordinaryGrant.ownerService(),
              ordinaryGrant.ownerInstanceId(),
              Instant.now(),
              null,
              statusRepository.findTimelinePreparation(qualifiedSource).orElseThrow(),
              null);
      redisOwner.requireGrantScope(ordinaryGrant, qualifiedSource, retainedEpoch, ordinaryIdentity);
      redisOwner.requireCurrent(ordinaryGrant);
      redisOwner.verifyInitializedTimeline(ordinaryGrant, preparation);
      assertThat(
              incarnationSource
                  .readCurrent(
                      CanonicalGameplayRegionIncarnationSource.RegionScope.from(qualifiedSource))
                  .stableCanonicalBytes())
          .containsExactly(currentIncarnation.stableCanonicalBytes());
      assertThat(ordinarySuccessor.executorFence())
          .isGreaterThan(ownerStatusBeforeSqlOutage.executorFence());
      assertThat(ordinarySuccessor.regionEpoch()).isEqualTo(retainedEpoch);
      assertThat(ordinarySuccessor.leaseTokenCorrelation())
          .isEqualTo(ordinaryGrant.tokenCorrelation());
      assertThat(ordinarySuccessor.lastCommittedTickId())
          .isEqualTo(ownerStatusBeforeSqlOutage.lastCommittedTickId());
      assertThat(ordinarySuccessor.lastCommittedTickBatchId())
          .isEqualTo(ownerStatusBeforeSqlOutage.lastCommittedTickBatchId());
      assertThat(statusRepository.find(qualifiedSource)).contains(ordinarySuccessor);
      assertThat(
              CanonicalGameplayRegionOwnerTransferRepository.frozen(
                  dsl,
                  qualifiedSource.tenantId(),
                  qualifiedSource.gameInstanceId(),
                  qualifiedSource.regionId()))
          .isFalse();
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void boundedTimelineCreationRejectsExpiryAndCapsNewLease() throws Exception {
    try (RedisFixture redis = RedisFixture.open()) {
      byte[] script;
      try (InputStream input =
          getClass()
              .getClassLoader()
              .getResourceAsStream("redis/lua/game-session-region-timeline-initialize.lua")) {
        assertThat(input).isNotNull();
        script = input.readAllBytes();
      }
      byte[] leaseKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  ACCOUNT_ID, CHARACTER_ID, CANONICAL_REGION_ID));
      byte[] metaKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(ACCOUNT_ID, CHARACTER_ID, CANONICAL_REGION_ID));
      byte[][] keys = {leaseKey, metaKey};
      byte[][] arguments = {
        ascii("gs_region_timeline_init/v5"),
        ascii("INITIALIZE"),
        ascii("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
        ascii("1"),
        ascii("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
        ascii("a".repeat(64)),
        ascii("30000"),
        ascii("-1"),
        ascii(""),
        ascii(""),
        ascii("1"),
        ascii("1"),
        ascii("1")
      };
      Long expired = redis.admin().eval(script, ScriptOutputType.INTEGER, keys, arguments);
      assertThat(expired).isEqualTo(-3L);
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      assertThat(redis.admin().type(metaKey)).isEqualTo("none");

      arguments[12] = ascii("9007199254740993");
      Long unrepresentable = redis.admin().eval(script, ScriptOutputType.INTEGER, keys, arguments);
      assertThat(unrepresentable).isEqualTo(-1L);
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      assertThat(redis.admin().type(metaKey)).isEqualTo("none");

      long submittedDeadline = redisTimeMillis(redis.admin()) + 10_000L;
      long frozenExpiry = submittedDeadline - 2_000L;
      arguments[10] = ascii(Long.toString(frozenExpiry));
      arguments[12] = ascii(Long.toString(submittedDeadline));
      Long initialized = redis.admin().eval(script, ScriptOutputType.INTEGER, keys, arguments);
      assertThat(initialized).isEqualTo(1L);
      assertThat(redis.admin().pttl(leaseKey)).isPositive();
      assertThat(redis.admin().pexpiretime(leaseKey)).isEqualTo(frozenExpiry);
      assertThat(redis.admin().pttl(metaKey)).isEqualTo(-1L);

      byte[] retainedMeta = redis.admin().dump(metaKey);
      assertThat(redis.admin().pexpire(leaseKey, 0)).isTrue();
      arguments[2] = ascii("dddddddd-dddd-4ddd-8ddd-dddddddddddd");
      arguments[11] = ascii("0");
      String retryCutoff = Long.toString(redisTimeMillis(redis.admin()) + 10_000L);
      arguments[10] = ascii(retryCutoff);
      arguments[12] = ascii(retryCutoff);
      Long retainedWithoutLease =
          redis.admin().eval(script, ScriptOutputType.INTEGER, keys, arguments);
      assertThat(retainedWithoutLease).isZero();
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      assertThat(redis.admin().dump(metaKey)).containsExactly(retainedMeta);
      assertThat(redis.admin().pttl(metaKey)).isEqualTo(-1L);
    }
  }

  @Test
  void installationRefusesCapturedBindingWithoutDurableClaimEvidence() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
      var redisOwner = redis.owner();
      WorldFixture world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory =
          org.mockito.Mockito.spy(
              new CanonicalGameplayBindingInventoryRepository(testSchema.dsl()));
      // Preflight compares two reads of the same synthetic evidence. Claim requalification
      // still locks and reads the real SQL rows.
      org.mockito.Mockito.doReturn(evidence)
          .when(inventory)
          .readProvisionalCasEvidence(TRANSITION_ID);
      org.mockito.Mockito.doNothing()
          .when(inventory)
          .requireSameProvisionalSource(
              org.mockito.ArgumentMatchers.same(evidence),
              org.mockito.ArgumentMatchers.same(evidence));
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(statusRepository, redisOwner, world, evidence, source, incarnation);
      var owner =
          owner(
              inventory, statusRepository, redisOwner, world, "missing-binding", incarnationSource);

      assertThatThrownBy(() -> owner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Durable binding transition does not exist");
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void successfulDeliveryCanInitializeWhileCompletionCallbackIsDelayed() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try {
      try (RedisFixture redis = RedisFixture.open()) {
        var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
        var redisOwner =
            new CanonicalGameplayRegionLeaseRedisOwner(
                redis.ownerClient(), RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
        WorldFixture world = WorldFixture.open();
        var incarnationSource = new ControlledStableIncarnationSource();
        var bindingEvidence = provisionalEvidence(world.request());
        var source = source(world.originalEvidence());
        var incarnation =
            incarnationSource.readCurrent(
                CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
        var preparation =
            statusRepository.prepareInitialTimeline(
                bindingEvidence,
                world.request(),
                world.resolver().resolve(world.request()),
                source,
                incarnation,
                redisOwner.requireTimelineAbsent(source, incarnation),
                NOW);
        long deadline = System.currentTimeMillis() + 10_000L;
        var deadlineBoundRedisOwner = redisOwner.forHandoffDeadline(Clock.systemUTC(), deadline);
        RuntimeIdentity identity =
            new RuntimeIdentity(
                "game-session-service",
                "overlapping-timeline-preparation",
                "localhost",
                NOW,
                "controlled-test",
                "controlled-sha",
                "controlled-image");

        var callbackEntered = new java.util.concurrent.CountDownLatch(1);
        var callbackRelease = new java.util.concurrent.CountDownLatch(1);
        var lifetime = new java.util.concurrent.CompletableFuture<Void>();
        var callback =
            lifetime.whenComplete((ignored, failure) -> {
              callbackEntered.countDown();
              try {
                if (!callbackRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))
                  throw new AssertionError("completion callback was not released");
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
              }
            });
        var retainedWorkRequested = new AtomicBoolean();
        var permits =
            (java.util.concurrent.Semaphore)
                org.springframework.test.util.ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS");
        int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
        try (AutoCloseable drainPermits =
                () -> {
                  if (retainedWorkRequested.get()) {
                    assertThat(permits.tryAcquire(slots, 5, TimeUnit.SECONDS))
                        .as("the closed preparation session returned its background permit")
                        .isTrue();
                    permits.release(slots);
                  }
                };
            AutoCloseable drainCallback =
                () -> {
                  callbackRelease.countDown();
                  if (retainedWorkRequested.get()) callback.get(5, TimeUnit.SECONDS);
                };
            var session =
                deadlineBoundRedisOwner.prepareTimelineInitialization(
                    preparation, Duration.ofSeconds(30), identity)) {
          retainedWorkRequested.set(true);
          var claim =
              session.runWithinRetainedPermit(
                  budget ->
                      statusRepository.forBudget(budget).beginInitialTimeline(preparation, NOW),
                  lifetime);
          assertThat(callbackEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
          assertThat(session.initialize(claim.orElseThrow())).isNotNull();
          assertThat(callback.isDone()).isFalse();
        }
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void ordinaryCompanionInventoryConnectionStaysOwnedDuringCancellation() throws Exception {
    assertOrdinaryCompanionOwnsConnections(true);
  }

  @Test
  void ordinaryCompanionStatusConnectionStaysOwnedDuringCancellation() throws Exception {
    assertOrdinaryCompanionOwnsConnections(false);
  }

  private void assertOrdinaryCompanionOwnsConnections(boolean inventoryRead) throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try {
      try (RedisFixture redis = RedisFixture.open()) {
        var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
        var redisOwner =
            new CanonicalGameplayRegionLeaseRedisOwner(
                redis.ownerClient(), RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
        WorldFixture world = WorldFixture.open();
        var incarnationSource = new ControlledStableIncarnationSource();
        var bindingEvidence = provisionalEvidence(world.request());
        var source = source(world.originalEvidence());
        var incarnation =
            incarnationSource.readCurrent(
                CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
        var preparation =
            statusRepository.prepareInitialTimeline(
                bindingEvidence,
                world.request(),
                world.resolver().resolve(world.request()),
                source,
                incarnation,
                redisOwner.requireTimelineAbsent(source, incarnation),
                NOW);
        long deadline = System.currentTimeMillis() + 10_000L;
        var deadlineBoundRedisOwner = redisOwner.forHandoffDeadline(Clock.systemUTC(), deadline);
        RuntimeIdentity identity =
            new RuntimeIdentity(
                "game-session-service",
                "overlapping-timeline-preparation",
                "localhost",
                NOW,
                "controlled-test",
                "controlled-sha",
                "controlled-image");

        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var releasedConnection = new java.util.concurrent.CountDownLatch(1);
        var providerReleaseFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var blockedConnection = new java.util.concurrent.atomic.AtomicReference<Connection>();
        var blockedDriver =
            new java.util.concurrent.atomic.AtomicReference<org.postgresql.jdbc.PgConnection>();
        var retiredBlockedConnection = new java.util.concurrent.CountDownLatch(1);
        var block = new java.util.concurrent.atomic.AtomicBoolean(true);
        String targetSelect =
            inventoryRead
                ? "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                : "SELECT * FROM game_session_region_runtime_status"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?";
        var originalProvider = testSchema.dsl().configuration().connectionProvider();
        var originals =
            java.util.Collections.synchronizedMap(
                new java.util.IdentityHashMap<Connection, Connection>());
        class InstrumentedConnectionProvider
            implements org.jooq.ConnectionProvider,
                CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer {
          @Override
          public Connection acquire() {
            Connection raw = originalProvider.acquire();
            Connection proxy =
                (Connection)
                    java.lang.reflect.Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (ignored, method, arguments) -> {
                          try {
                            Object value = method.invoke(raw, arguments);
                            if (value instanceof java.sql.PreparedStatement statement
                                && arguments != null
                                && arguments.length > 0
                                && arguments[0] instanceof String sql
                                && sql.startsWith(targetSelect)) {
                              return java.lang.reflect.Proxy.newProxyInstance(
                                  java.sql.PreparedStatement.class.getClassLoader(),
                                  new Class<?>[] {java.sql.PreparedStatement.class},
                                  (unused, statementMethod, statementArguments) -> {
                                    if (statementMethod.getName().startsWith("execute")
                                        && block.compareAndSet(true, false)) {
                                      blockedConnection.set(raw);
                                      blockedDriver.set(
                                          raw.unwrap(org.postgresql.jdbc.PgConnection.class));
                                      entered.countDown();
                                      boolean done = false;
                                      long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                      while (!done && System.nanoTime() < stop) {
                                        try {
                                          done = release.await(100, TimeUnit.MILLISECONDS);
                                        } catch (InterruptedException ignoredInterrupt) {
                                          /* blocked provider fixture */
                                        }
                                      }
                                      if (!done)
                                        throw new AssertionError(
                                            "SQL fixture release not signalled");
                                    }
                                    try {
                                      return statementMethod.invoke(statement, statementArguments);
                                    } catch (java.lang.reflect.InvocationTargetException error) {
                                      throw error.getCause();
                                    }
                                  });
                            }
                            return value;
                          } catch (java.lang.reflect.InvocationTargetException error) {
                            throw error.getCause();
                          }
                        });
            originals.put(proxy, raw);
            return proxy;
          }

          @Override
          public void release(Connection connection) {
            Connection raw = originals.remove(connection);
            try {
              originalProvider.release(raw);
            } catch (RuntimeException | Error failure) {
              providerReleaseFailure.compareAndSet(null, failure);
              throw failure;
            }
            if (raw == blockedConnection.get()) releasedConnection.countDown();
          }

          @Override
          public void retire(Connection connection) throws java.sql.SQLException {
            Connection raw = originals.get(connection);
            retireControlledPostgresConnection(raw);
            if (raw == blockedConnection.get()) retiredBlockedConnection.countDown();
          }
        }
        var instrumentedProvider = new InstrumentedConnectionProvider();
        var instrumentedDsl =
            DSL.using(testSchema.dsl().configuration().derive(instrumentedProvider));
        var inventory = new CanonicalGameplayBindingInventoryRepository(instrumentedDsl);
        var status = new CanonicalGameplayRegionRuntimeStatusRepository(instrumentedDsl);
        var owner =
            ownerWithLiveClock(
                inventory,
                status,
                redisOwner,
                world,
                "ordinary-companion-connection",
                incarnationSource);
        var lifetime = new java.util.concurrent.CompletableFuture<Void>();
        var outcome = new java.util.concurrent.CompletableFuture<Throwable>();
        var companionInvoked = new AtomicBoolean();
        var operationCutoff = new AtomicReference<Deadline>();
        var returnedAt = new AtomicReference<Deadline>();
        var retainedCaller = new AtomicReference<Thread>();
        var permits =
            (java.util.concurrent.Semaphore)
                org.springframework.test.util.ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS");
        int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
        try (AutoCloseable drainPermits =
                () -> {
                  assertThat(permits.tryAcquire(slots, 5, TimeUnit.SECONDS))
                      .as(
                          "the closed preparation session returned its background permit after disposal")
                      .isTrue();
                  permits.release(slots);
                };
            AutoCloseable drainCompanion =
                () -> {
                  release.countDown();
                  var caller = retainedCaller.get();
                  if (caller != null) {
                    caller.join(5000);
                    assertThat(caller.isAlive())
                        .as("retained caller exited before fixture teardown")
                        .isFalse();
                  }
                  if (companionInvoked.get()) lifetime.get(5, TimeUnit.SECONDS);
                };
            var context = io.grpc.Context.current().withCancellation();
            var session =
                deadlineBoundRedisOwner.prepareTimelineInitialization(
                    preparation, Duration.ofSeconds(30), identity)) {
          var caller =
              Thread.ofVirtual()
                  .start(() ->
                      context.run(() -> {
                        Throwable result;
                        try {
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                              Clock.systemUTC(),
                              deadline,
                              outer -> {
                                companionInvoked.set(true);
                                return session.runWithinRetainedPermit(
                                    retainedBudget -> {
                                      operationCutoff.set(
                                          outer
                                              .operationDeadline()
                                              .minimum(retainedBudget.operationDeadline()));
                                      return inventoryRead
                                          ? owner.readInstallationInventory(
                                              inventory.forBudget(outer),
                                              null,
                                              deadline,
                                              retainedBudget,
                                              CanonicalGameplayBindingInventoryRepository
                                                  ::readSnapshot)
                                          : owner.withTransferStatusRepository(
                                              status.forBudget(outer),
                                              null,
                                              deadline,
                                              retainedBudget,
                                              repository -> repository.find(source));
                                    },
                                    lifetime);
                              });
                          result = new AssertionError("cancelled outer worker completed");
                        } catch (Throwable failure) {
                          result = failure;
                        }
                        returnedAt.set(Deadline.after(0, TimeUnit.NANOSECONDS));
                        outcome.complete(result);
                      }));
          retainedCaller.set(caller);
          assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
          assertThat(blockedDriver.get().isClosed()).isFalse();
          assertThat(outcome).isNotCompleted();
          var cancellationStartedAt = Deadline.after(0, TimeUnit.NANOSECONDS);
          context.cancel(new IllegalStateException("cancel outer installation"));
          assertThat(outcome.get(5, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
          assertThat(returnedAt.get()).isNotNull();
          assertThat(returnedAt.get().compareTo(cancellationStartedAt))
              .as("caller returns promptly after cancellation")
              .isGreaterThan(0);
          assertThat(returnedAt.get().compareTo(cancellationStartedAt.offset(4, TimeUnit.SECONDS)))
              .as("caller returns promptly after cancellation")
              .isLessThan(0);
          assertThat(returnedAt.get().compareTo(operationCutoff.get()))
              .as("cancellation returns while the original operation budget is still live")
              .isLessThan(0);
          caller.join(5000);
          assertThat(caller.isAlive()).isFalse();
          assertThat(retiredBlockedConnection.await(5, TimeUnit.SECONDS))
              .as("cancellation retires the exact loan while its statement worker is blocked")
              .isTrue();
          assertThat(blockedDriver.get().isClosed()).isTrue();
          assertThat(lifetime.isDone()).isFalse();
          assertThat(releasedConnection.getCount())
              .as("physical retirement does not return the loan while the worker is blocked")
              .isEqualTo(1);
          release.countDown();
          lifetime.get(5, TimeUnit.SECONDS);
          assertThat(providerReleaseFailure.get()).isNull();
          assertThat(releasedConnection.await(5, TimeUnit.SECONDS)).isTrue();
        }
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void preparedTimelineIncarnationReadReusesPermitWhenBothBackgroundSlotsAreHeld()
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try {
      try (RedisFixture redis = RedisFixture.open()) {
        var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
        var redisOwner =
            new CanonicalGameplayRegionLeaseRedisOwner(
                redis.ownerClient(), RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
        WorldFixture world = WorldFixture.open();
        var incarnationSource = new ControlledStableIncarnationSource();
        var bindingEvidence = provisionalEvidence(world.request());
        var source = source(world.originalEvidence());
        var incarnation =
            incarnationSource.readCurrent(
                CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
        var preparation =
            statusRepository.prepareInitialTimeline(
                bindingEvidence,
                world.request(),
                world.resolver().resolve(world.request()),
                source,
                incarnation,
                redisOwner.requireTimelineAbsent(source, incarnation),
                NOW);
        long deadline = System.currentTimeMillis() + 10_000L;
        var deadlineBoundRedisOwner = redisOwner.forHandoffDeadline(Clock.systemUTC(), deadline);
        RuntimeIdentity identity =
            new RuntimeIdentity(
                "game-session-service",
                "overlapping-timeline-preparation",
                "localhost",
                NOW,
                "controlled-test",
                "controlled-sha",
                "controlled-image");
        var bindingInventory = new CanonicalGameplayBindingInventoryRepository(testSchema.dsl());
        var permits =
            (java.util.concurrent.Semaphore)
                java.util.Objects.requireNonNull(
                    org.springframework.test.util.ReflectionTestUtils.getField(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                        "BACKGROUND_OPERATIONS"));
        int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;

        try (AutoCloseable drain =
                () -> {
                  boolean returned = permits.tryAcquire(slots, 5, TimeUnit.SECONDS);
                  try {
                    assertThat(returned)
                        .as(
                            "both prepared and companion background permits are released before fixture exit")
                        .isTrue();
                  } finally {
                    if (returned) permits.release(slots);
                  }
                };
            CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization first =
                deadlineBoundRedisOwner.prepareTimelineInitialization(
                    preparation, Duration.ofSeconds(30), identity);
            CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization second =
                deadlineBoundRedisOwner.prepareTimelineInitialization(
                    preparation, Duration.ofSeconds(30), identity)) {
          var companionPermitReleased = new java.util.concurrent.CompletableFuture<Void>();
          var claim =
              first.runWithinRetainedPermit(
                  retainedBudget -> {
                    assertThatThrownBy(() ->
                            CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                                Clock.systemUTC(), deadline, ignored -> true))
                        .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> first.runWithinRetainedPermit(ignored -> null))
                        .isInstanceOf(IllegalStateException.class);
                    assertThat(
                            bindingInventory.withinTransferRead(
                                retainedBudget,
                                CanonicalGameplayBindingInventoryRepository::readSnapshot))
                        .isNotNull();
                    assertThat(
                            ownerWithLiveClock(
                                    bindingInventory,
                                    statusRepository,
                                    redisOwner,
                                    world,
                                    "retained-permit-incarnation",
                                    incarnationSource)
                                .readInstallationIncarnation(retainedBudget, source))
                        .isEqualTo(incarnation);
                    return new CanonicalGameplayRegionRuntimeStatusRepository(
                            retainedBudget.sql(testSchema.dsl()))
                        .beginInitialTimeline(preparation, NOW);
                  },
                  companionPermitReleased);
          assertThat(claim)
              .hasValueSatisfying(
                  permit -> assertThat(permit.operationId()).isEqualTo(preparation.operationId()));
          companionPermitReleased.get(5, TimeUnit.SECONDS);
        }
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void leaseLostDuringFinalStatusReadCannotReturnInstallation() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var status =
          org.mockito.Mockito.spy(new CanonicalGameplayRegionRuntimeStatusRepository(schema.dsl()));
      var redisOwner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
      WorldFixture world = WorldFixture.open();
      var incarnation = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      var source = source(world.originalEvidence());
      var installedReads = new java.util.concurrent.atomic.AtomicInteger();
      org.mockito.Mockito.doAnswer(
              invocation -> {
                Object result = invocation.callRealMethod();
                // The owner row and the finished start commit together, so a row means installed.
                // Verification reads it twice, and Redis is checked again between the two.
                if (((java.util.Optional<?>) result).isPresent()
                    && installedReads.incrementAndGet() == 2) {
                  // Deterministically model lease expiry while the final blocking SQL read is in
                  // flight.
                  String key =
                      CanonicalGameplayRegionRedisKeys.lease(
                          source.tenantId(), source.gameInstanceId(), source.regionId());
                  assertThat(redis.admin().pexpire(ascii(key), 0L)).isTrue();
                }
                return result;
              })
          .when(status)
          .find(source);
      var owner = owner(inventory, status, redisOwner, world, "lease-lost-final-read", incarnation);
      assertThatThrownBy(() -> owner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(installedReads).hasValue(2);
      assertThat(status.findTimelinePreparation(source).orElseThrow().phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
    } finally {
      dropSchema(schema.schema());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"game_session_movement_root", "game_session_canonical_movement_batch"})
  void expiredOrdinaryInstallationRetiresBlockedMoveReadBeforeWorld(String table) throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (var pool = newCompositionPool(schema);
        var holder = schema.dataSource().getConnection()) {
      pool.setMaximumPoolSize(1);
      var sql = DSL.using(pool, SQLDialect.POSTGRES);
      WorldFixture world = WorldFixture.open();
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      var evidence = provisionalEvidence(world.request());
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(any())).thenReturn(inventory);
      var observed = new AtomicReference<Deadline>();
      var incarnation =
          new OrdinaryDevRegionIncarnationSource(
              deadline -> {
                observed.set(deadline);
                throw new IllegalStateException("Stop at the World registration read");
              },
              sql);
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              new CanonicalGameplayRegionRuntimeStatusRepository(schema.dsl()),
              mock(CanonicalGameplayRegionLeaseRedisOwner.class),
              incarnation,
              world.resolver(),
              runtimeIdentity("ordinary-blocked-move"),
              Duration.ofSeconds(30),
              Clock.systemUTC(),
              true);

      int pid = sql.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      holder.setAutoCommit(false);
      var held = DSL.using(holder, SQLDialect.POSTGRES);
      held.execute("LOCK TABLE {0} IN ACCESS EXCLUSIVE MODE", DSL.name(table));
      var pending =
          CompletableFuture.supplyAsync(() ->
              catchThrowable(() ->
                  owner.installForTransition(
                      null,
                      TRANSITION_ID,
                      world.request(),
                      null,
                      System.currentTimeMillis() + 2250L)));
      await()
          .atMost(Duration.ofSeconds(2))
          .until(() ->
              held.fetchSingle("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))", pid)
                  .get(0, Boolean.class));
      assertThat(pending.get(4, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
      // Keep the table locked until the exact backend and both worker slots are free.
      var permits =
          (java.util.concurrent.Semaphore)
              org.springframework.test.util.ReflectionTestUtils.getField(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                  "BACKGROUND_OPERATIONS");
      int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
      assertThat(permits.tryAcquire(slots, 2, TimeUnit.SECONDS)).isTrue();
      permits.release(slots);
      await()
          .atMost(Duration.ofSeconds(2))
          .until(() ->
              pool.getHikariPoolMXBean().getActiveConnections() == 0
                  && schema.dsl().fetchOne("SELECT 1 FROM pg_stat_activity WHERE pid = ?", pid)
                      == null);
      assertThat(observed.get()).isNull();
      holder.rollback();

      // A fresh attempt gets a fresh connection and passes only its remaining time to World.
      long cutoff = System.currentTimeMillis() + 2000L;
      var latest = Deadline.after(2100L, TimeUnit.MILLISECONDS);
      assertThatThrownBy(
              () -> owner.installForTransition(null, TRANSITION_ID, world.request(), null, cutoff))
          .isInstanceOf(IllegalStateException.class);
      assertThat(observed.get()).isNotNull().isLessThanOrEqualTo(latest);
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void ordinaryInstallationBorrowsAdmissionWhenOtherBackgroundSlotIsHeld() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var status = new CanonicalGameplayRegionRuntimeStatusRepository(schema.dsl());
      var redisOwner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
      WorldFixture world = WorldFixture.open();
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      var evidence = provisionalEvidence(world.request());
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(org.mockito.ArgumentMatchers.any())).thenReturn(inventory);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              status,
              redisOwner,
              new ControlledStableIncarnationSource(),
              world.resolver(),
              new RuntimeIdentity(
                  "game-session-service",
                  "ordinary-borrowed-admission",
                  "localhost",
                  NOW,
                  "controlled-test",
                  "controlled-sha",
                  "controlled-image"),
              Duration.ofSeconds(30),
              Clock.systemUTC(),
              true);
      assertThat(CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS)
          .isEqualTo(2);
      var retainedWork = new CompletableFuture<Void>();
      var slotReleased = new CountDownLatch(1);
      try {
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
            Clock.systemUTC(),
            Long.MAX_VALUE,
            budget -> {
              budget.retainUntilCompletion(retainedWork);
              return null;
            },
            slotReleased::countDown);
        var installed = owner.installForTransition(TRANSITION_ID, world.request());
        assertThat(slotReleased.getCount()).as("other background slot is still held").isOne();
        var source = source(world.originalEvidence());
        assertThat(status.find(source)).contains(installed.status);
        assertThat(status.findTimelinePreparation(source).orElseThrow().phase())
            .isEqualTo(
                CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
        assertThat(world.observedDeadlines).isNotEmpty();
      } finally {
        retainedWork.complete(null);
        assertThat(slotReleased.await(2, TimeUnit.SECONDS)).isTrue();
      }
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void ordinaryLedgerRefusesPositiveFinalLeaseReplyDeliveredAfterPhysicalExpiry() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open();
        var pool = newCompositionPool(schema)) {
      var dsl = DSL.using(pool, SQLDialect.POSTGRES);
      var status = new CanonicalGameplayRegionRuntimeStatusRepository(dsl);
      var world = WorldFixture.open();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(any())).thenReturn(inventory);
      doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              any(CanonicalGameplayOriginalNewCapacityExecutionBudget.class), any());
      var armed = new AtomicBoolean();
      var leaseReads = new AtomicInteger();
      var positiveReply = new AtomicLong();
      var delayedRedis = delayFinalMovementLeaseRead(redis, armed, leaseReads, positiveReply);
      var redisOwner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              delayedRedis, RedisFixture.clientUri(PRINCIPAL, PASSWORD), redis.catalog());
      Clock clock = Clock.systemUTC();
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              status,
              redisOwner,
              new ControlledStableIncarnationSource(),
              world.resolver(),
              runtimeIdentity("ordinary-move-delayed-final-lease"),
              Duration.ofSeconds(30),
              clock,
              true);
      var installed = owner.installForTransition(TRANSITION_ID, world.request());
      redis.owner().forInstallation(clock).renew(installed.grant, Duration.ofSeconds(30));

      // The ordinary first installation itself serves the region; it keeps provisional evidence.
      assertThat(installed.evidence).isNotNull();
      var serving = installed;
      var batches = new CanonicalMovementBatchRepository(dsl);
      serving
          .observeMovementLedger(
              batches,
              CanonicalGameplayRegionExecutionCurrentness.Phase.READ,
              OperationDeadline.start(clock, Long.MAX_VALUE))
          .requireClear();

      armed.set(true);
      assertThatThrownBy(() ->
              serving.observeMovementLedger(
                  batches,
                  CanonicalGameplayRegionExecutionCurrentness.Phase.READ,
                  OperationDeadline.start(clock, Long.MAX_VALUE)))
          .isInstanceOf(IllegalStateException.class);
      assertThat(leaseReads.get()).isEqualTo(2);
      assertThat(positiveReply.get())
          .as("actual final Redis READ succeeded before expiry")
          .isPositive();
      assertThat(redis.admin().pttl(ascii(installed.grant.key()))).isEqualTo(-2L);
      assertThat(status.find(installed.source)).contains(installed.status);
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void incompatibleInitialLeaseWindowLeavesThePreparedClaimAvailable() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open();
        var pool = newCompositionPool(schema)) {
      var status =
          new CanonicalGameplayRegionRuntimeStatusRepository(DSL.using(pool, SQLDialect.POSTGRES));
      var redisOwner = redis.owner();
      var world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(org.mockito.ArgumentMatchers.any())).thenReturn(inventory);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation = prepareTimeline(status, redisOwner, world, evidence, source, incarnation);
      var identity = runtimeIdentity("initial-lease-window");
      var clock = Clock.systemUTC();
      java.util.function.Function<Duration, CanonicalGameplayRegionLeaseOwner> ownerForTtl =
          ttl ->
              new CanonicalGameplayRegionLeaseOwner(
                  inventory,
                  status,
                  redisOwner,
                  incarnationSource,
                  world.resolver(),
                  identity,
                  ttl,
                  clock,
                  true);

      var shortLeaseOwner = ownerForTtl.apply(Duration.ofSeconds(1));
      assertThatThrownBy(() ->
              shortLeaseOwner.installForTransition(
                  null, TRANSITION_ID, world.request(), null, clock.millis() + 5_000L))
          .isInstanceOf(IllegalStateException.class);
      assertThat(status.find(source)).isEmpty();
      assertPreparedTimelineUnchanged(schema.dsl(), status, redis, source, preparation);

      var compatibleOwner = ownerForTtl.apply(Duration.ofSeconds(30));
      var installed =
          compatibleOwner.installForTransition(
              null, TRANSITION_ID, world.request(), null, clock.millis() + 5_000L);
      var committedPreparation = status.findTimelinePreparation(source).orElseThrow();
      assertThat(committedPreparation.operationId()).isEqualTo(preparation.operationId());
      assertThat(committedPreparation.sourceDigest()).isEqualTo(preparation.sourceDigest());
      assertThat(initializationClaim(schema.dsl(), preparation.operationId())).isNotNull();
      assertThat(status.find(source)).contains(installed.status);
      assertThat(status.hasExactInstalledTimeline(committedPreparation, installed.status)).isTrue();
      assertThat(redis.admin().type(ascii(installed.grant.key()))).isEqualTo("string");
    } finally {
      dropSchema(schema.schema());
    }
  }

  @Test
  void installationDeadlineDuringSourceRecheckLeavesPreparedPermission() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open();
        var pool = newCompositionPool(testSchema)) {
      var claims = new java.util.concurrent.atomic.AtomicInteger();
      var claimObserver =
          new org.jooq.impl.DefaultExecuteListener() {
            @Override
            public void executeStart(org.jooq.ExecuteContext context) {
              String sql = context.sql();
              if (sql != null
                  && sql.contains("UPDATE game_session_region_timeline_preparation")
                  && sql.contains("SET phase = 'INITIALIZING'")) claims.incrementAndGet();
            }
          };
      var statusRepository =
          new CanonicalGameplayRegionRuntimeStatusRepository(
              DSL.using(
                  DSL.using(pool, SQLDialect.POSTGRES)
                      .configuration()
                      .derive(new org.jooq.impl.DefaultExecuteListenerProvider(claimObserver))));
      var redisOwner = redis.owner();
      WorldFixture world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(org.mockito.ArgumentMatchers.any())).thenReturn(inventory);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(statusRepository, redisOwner, world, evidence, source, incarnation);
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              statusRepository,
              redisOwner,
              incarnationSource,
              world.resolver(),
              runtimeIdentity("expired-before-claim"),
              Duration.ofSeconds(30),
              Clock.systemUTC(),
              true);
      var evaluations = new java.util.concurrent.atomic.AtomicInteger();
      var redisObserver =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              if (event.getCommand().getType() == CommandType.EVALSHA)
                evaluations.incrementAndGet();
            }
          };
      redis.ownerClient().addListener(redisObserver);
      try (var scheduler = Executors.newSingleThreadScheduledExecutor();
          var caller = Context.current().withDeadlineAfter(4L, TimeUnit.SECONDS, scheduler)) {
        var recheckReached = new CountDownLatch(1);
        var recheckReleased = new CountDownLatch(1);
        var recheckDeadline = new AtomicReference<Deadline>();
        var callerExpired = new CountDownLatch(1);
        caller.addListener(ignored -> callerExpired.countDown(), Runnable::run);
        // Hold the second source read, after PROBE, until the real incoming deadline expires.
        world.setAfterRead(
            2,
            () -> {
              recheckDeadline.set(world.observedDeadlines.getLast());
              recheckReached.countDown();
              try {
                assertThat(callerExpired.await(5, TimeUnit.SECONDS)).isTrue();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
              } finally {
                recheckReleased.countDown();
              }
            });
        assertThatThrownBy(
                () -> caller.call(() -> owner.installForTransition(TRANSITION_ID, world.request())))
            .isInstanceOf(IllegalStateException.class);
        assertThat(recheckReached.await(0, TimeUnit.SECONDS)).isTrue();
        assertThat(callerExpired.await(1, TimeUnit.SECONDS)).isTrue();
        var callerDeadline = java.util.Objects.requireNonNull(caller.getDeadline());
        assertThat(callerDeadline.isExpired()).isTrue();
        assertThat(recheckDeadline).hasValue(callerDeadline);
        assertThat(recheckReleased.await(1, TimeUnit.SECONDS)).isTrue();
        var backgroundPermits =
            (java.util.concurrent.Semaphore)
                java.util.Objects.requireNonNull(
                    org.springframework.test.util.ReflectionTestUtils.getField(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                        "BACKGROUND_OPERATIONS"));
        int backgroundPermitCount =
            CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
        boolean permitsRestored =
            backgroundPermits.tryAcquire(backgroundPermitCount, 5, TimeUnit.SECONDS);
        try {
          assertThat(permitsRestored)
              .as("the expired installation worker restores its background admission permit")
              .isTrue();
        } finally {
          if (permitsRestored) backgroundPermits.release(backgroundPermitCount);
        }
        assertThat(claims).hasValue(0);
        assertThat(evaluations).as("PROBE only, no INITIALIZE").hasValue(1);
      } finally {
        redis.ownerClient().removeListener(redisObserver);
      }
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "expire after claim UPDATE: {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void installationRefusesTheClaimOnceTheFrozenRedisCutoffHasPassed(boolean afterUpdate)
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open();
        var pool = newCompositionPool(testSchema)) {
      var expireAfterUpdate = new AtomicReference<Runnable>();
      var claimUpdates = new AtomicInteger();
      var claimListener =
          new org.jooq.impl.DefaultExecuteListener() {
            @Override
            public void executeEnd(org.jooq.ExecuteContext context) {
              String statement = context.sql();
              if (statement != null && statement.contains("SET phase = 'INITIALIZING'")) {
                claimUpdates.incrementAndGet();
                if (afterUpdate) java.util.Objects.requireNonNull(expireAfterUpdate.get()).run();
              }
            }
          };
      var configuration = DSL.using(pool, SQLDialect.POSTGRES).configuration();
      var statusRepository =
          new CanonicalGameplayRegionRuntimeStatusRepository(
              DSL.using(
                  configuration.derive(
                      new org.jooq.impl.DefaultExecuteListenerProvider(claimListener))));
      var redisOwner = redis.owner();
      WorldFixture world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(org.mockito.ArgumentMatchers.any())).thenReturn(inventory);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(statusRepository, redisOwner, world, evidence, source, incarnation);
      var probeCutoff = new AtomicLong();
      var observedAfterCutoff = new AtomicLong();
      Runnable expire =
          () -> {
            // Leave room for Redis TIME quantization and thread scheduling at the boundary.
            awaitRedisTimelineCutoff(redis.admin(), Math.addExact(probeCutoff.get(), 100L));
            observedAfterCutoff.set(redisTimeMillis(redis.admin()));
            assertThat(world.observedDeadlines.getFirst().isExpired())
                .as("outer native deadline remains live at the frozen Redis cutoff")
                .isFalse();
          };
      if (afterUpdate) expireAfterUpdate.set(expire);
      world.resetReads();
      // The second World read runs after PROBE but before the sole permission can be claimed.
      if (!afterUpdate) world.setAfterRead(2, expire);
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              statusRepository,
              new CanonicalGameplayRegionLeaseRedisOwner(
                  delayFirstRedisTimeReply(redis.ownerClient()),
                  RedisFixture.clientUri(PRINCIPAL, PASSWORD),
                  redis.catalog()),
              incarnationSource,
              world.resolver(),
              runtimeIdentity("definitive-expiry-after-claim"),
              Duration.ofSeconds(30),
              Clock.systemUTC(),
              true);
      // A separate autocommit data source read at actual command dispatch proves the SQL
      // claim was visible outside its transaction. The earlier Redis PROBE sees PREPARED.
      var initialize = new AtomicReference<RedisCommand<Object, Object, Object>>();
      var completed = new CompletableFuture<Object>();
      var probeResults = new java.util.concurrent.CopyOnWriteArrayList<Object>();
      var observedOwnerCommand =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              var command = event.getCommand();
              if (command.getType() != CommandType.EVALSHA) return;
              String arguments = command.getArgs().toCommandString();
              if (!arguments.contains("value<PROBE>") && !arguments.contains("value<INITIALIZE>"))
                return;
              String phase =
                  testSchema
                      .dsl()
                      .fetchSingle(
                          "SELECT phase FROM game_session_region_timeline_preparation"
                              + " WHERE initialization_operation_id = ?",
                          preparation.operationId())
                      .get(0, String.class);
              if (arguments.contains("value<INITIALIZE>")) {
                assertThat(phase).isEqualTo("INITIALIZING");
                assertThat(initialize.compareAndSet(null, command)).isTrue();
              } else {
                assertThat(phase).isEqualTo("PREPARED");
                assertThat(probeCutoff.compareAndSet(0L, timelineCommandCutoff(command))).isTrue();
              }
            }

            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              if (event.getCommand().getType() == CommandType.EVALSHA
                  && event.getCommand() != initialize.get()) {
                probeResults.add(event.getCommand().getOutput().get());
              }
              if (event.getCommand() != initialize.get()) return;
              completed.complete(event.getCommand().getOutput().get());
            }
          };
      redis.ownerClient().addListener(observedOwnerCommand);
      try {
        var failedInstall =
            catchThrowable(() -> owner.installForTransition(TRANSITION_ID, world.request()));
        assertThat(claimUpdates).hasValue(afterUpdate ? 1 : 0);
        assertThat(failedInstall)
            .isInstanceOf(RuntimeException.class)
            .hasStackTraceContaining("requireBeforeRedisCutoff");
        // The cutoff prevents a committed permission and no INITIALIZE is sent.
        assertThat(initialize.get())
            .as("no INITIALIZE after Redis cutoff; install refusal: %s", failedInstall)
            .isNull();
        assertThat(completed).isNotDone();
        // PROBE succeeded, Redis time had passed the cutoff, and the SQL gate refused.
        assertThat(probeResults).containsExactly(4L);
        assertThat(observedAfterCutoff.get()).isGreaterThanOrEqualTo(probeCutoff.get());
      } finally {
        redis.ownerClient().removeListener(observedOwnerCommand);
      }
      world.setAfterRead(2, () -> {});
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CommandType.class,
      names = {"SET", "TIME"})
  void installationHoldsTheClaimAfterAPostClaimPermissionRefusal(CommandType commandPermission)
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open();
        var pool = newCompositionPool(schema)) {
      var repository =
          new CanonicalGameplayRegionRuntimeStatusRepository(DSL.using(pool, SQLDialect.POSTGRES));
      var redisOwner = redis.owner();
      var world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var evidence = provisionalEvidence(world.request());
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(inventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(evidence);
      when(inventory.forBudget(org.mockito.ArgumentMatchers.any())).thenReturn(inventory);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                java.util.function.Function<CanonicalGameplayBindingInventoryRepository, Object>
                    read = invocation.getArgument(1);
                return read.apply(inventory);
              })
          .when(inventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class),
              org.mockito.ArgumentMatchers.any());
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(repository, redisOwner, world, evidence, source, incarnation);
      var owner =
          new CanonicalGameplayRegionLeaseOwner(
              inventory,
              repository,
              redisOwner,
              incarnationSource,
              world.resolver(),
              runtimeIdentity("acl-change"),
              Duration.ofSeconds(30),
              Clock.systemUTC(),
              true);
      var probe = new CompletableFuture<Object>();
      var initialize = new CompletableFuture<Object>();
      var refusedClaim = new AtomicReference<UUID>();
      var permissionChange =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              var command = event.getCommand();
              if (command.getType() == CommandType.EVALSHA
                  && command.getArgs().toCommandString().contains("value<INITIALIZE>")
                  && refusedClaim.get() == null) {
                // A separate autocommit connection can see the claim only after SQL commits.
                refusedClaim.set(initializationClaim(schema.dsl(), preparation.operationId()));
                redis.setOwnerCommandAllowed(commandPermission, false);
              }
            }

            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              var command = event.getCommand();
              if (command.getType() != CommandType.EVALSHA) return;
              String arguments = command.getArgs().toCommandString();
              if (arguments.contains("value<PROBE>")) probe.complete(command.getOutput().get());
              if (arguments.contains("value<INITIALIZE>")) {
                initialize.complete(command.getOutput().get());
              }
            }
          };
      redis.ownerClient().addListener(permissionChange);
      try {
        assertThatThrownBy(() -> owner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(probe.get(2, TimeUnit.SECONDS)).isEqualTo(4L);
        assertThat(refusedClaim.get()).isNotNull();
        assertThat(initialize.get(2, TimeUnit.SECONDS)).isEqualTo(-4L);
        // Permissions are checked before either write, and the consumed claim stays held.
        assertHeldWithoutRedisWrites(schema.dsl(), repository, redis, source, preparation);
      } finally {
        redis.ownerClient().removeListener(permissionChange);
        redis.setOwnerCommandAllowed(commandPermission, true);
      }

      assertThatThrownBy(() -> owner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertHeldWithoutRedisWrites(schema.dsl(), repository, redis, source, preparation);
      assertThat(initializationClaim(schema.dsl(), preparation.operationId()))
          .isEqualTo(refusedClaim.get());
    } finally {
      dropSchema(schema.schema());
    }
  }

  enum StartCutOff {
    ROW,
    CLAIM,
    REDIS_WRITE,
    RECORDED
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "cut off after {0}, other player {1}")
  @org.junit.jupiter.params.provider.CsvSource({
    "ROW,false", "ROW,true", "CLAIM,false", "CLAIM,true",
    "REDIS_WRITE,false", "REDIS_WRITE,true", "RECORDED,false", "RECORDED,true"
  })
  void laterPlayTakesThePlaceOfAnUnfinishedFirstStart(StartCutOff cutOff, boolean otherPlayer)
      throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      var first = starts.begin(starts.world, cutOff);
      var next = otherPlayer ? starts.otherPlayer() : starts.world;
      if (cutOff.compareTo(StartCutOff.REDIS_WRITE) >= 0) {
        // The first process may still be writing while its lease lives.
        starts.assertRefusedUnchanged(next);
        starts.endLease();
      }

      var second = starts.play(next);

      assertThat(starts.phase(first)).isEqualTo("SUPERSEDED");
      starts.assertInstalled(second);
      // Its write arriving now, or once the new lease has ended, changes nothing.
      assertThat(starts.lateWrite(first)).isZero();
      starts.endLease();
      byte[] baseline = starts.redis.admin().dump(starts.metaKey);
      assertThat(starts.lateWrite(first)).isZero();
      assertThat(starts.redis.admin().type(starts.leaseKey)).isEqualTo("none");
      assertThat(starts.redis.admin().dump(starts.metaKey)).containsExactly(baseline);
    }
  }

  @Test
  void delayedWriteOfAnEarlierStartIsStillReplaceableAfterASecondUnfinishedOne() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      var first = starts.begin(starts.world, StartCutOff.CLAIM);
      var second = starts.begin(starts.world, StartCutOff.ROW);
      assertThat(starts.phase(first)).isEqualTo("SUPERSEDED");

      // The first write lands just before the second start's own.
      assertThat(starts.lateWrite(first)).isEqualTo(1L);
      var status = starts.status;
      assertThatThrownBy(() ->
              starts.redisOwner.prepareTimelineInitialization(
                  second.preparation(),
                  status.findStartLineage(starts.source),
                  Duration.ofSeconds(30),
                  runtimeIdentity("second-start")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(starts.phase(second)).isEqualTo("PREPARED");
      starts.endLease();

      var third = starts.play(starts.world);

      assertThat(starts.phase(second)).isEqualTo("SUPERSEDED");
      starts.assertInstalled(third);
      assertThat(starts.lateWrite(second)).isZero();
    }
  }

  @Test
  void delayedReplacementOfABaselineThatAnotherStartReplacedChangesNothing() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      var first = starts.begin(starts.world, StartCutOff.REDIS_WRITE);
      starts.endLease();
      // The second start names the first one's baseline, and a third replaces that baseline.
      var second = starts.begin(starts.world, StartCutOff.ROW);
      var third = starts.play(starts.world);
      starts.assertInstalled(third);
      starts.endLease();
      byte[] baseline = starts.redis.admin().dump(starts.metaKey);

      assertThat(starts.lateWrite(second, first)).isZero();

      assertThat(starts.redis.admin().type(starts.leaseKey)).isEqualTo("none");
      assertThat(starts.redis.admin().dump(starts.metaKey)).containsExactly(baseline);
    }
  }

  @Test
  void secondStartAlsoReplacesADelayedWriteThatLandedAfterItsOwnRow() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      var first = starts.begin(starts.world, StartCutOff.CLAIM);
      var second = starts.begin(starts.world, StartCutOff.ROW);
      assertThat(starts.lateWrite(first)).isEqualTo(1L);
      starts.endLease();

      starts
          .owner(second.transitionId(), starts.world)
          .installForTransition(second.transitionId(), starts.world.request());

      starts.assertInstalled(second.transitionId());
    }
  }

  @Test
  void emptyRedisAllowsRecoveryWhenNeitherStartWroteABaseline() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      starts.begin(starts.world, StartCutOff.CLAIM);
      var second = starts.begin(starts.world, StartCutOff.ROW);

      var third = starts.play(starts.world);

      assertThat(starts.phase(second)).isEqualTo("SUPERSEDED");
      starts.assertInstalled(third);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = StartCutOff.class,
      names = {"REDIS_WRITE", "RECORDED"})
  void recordedBaselineThatIsMissingStaysRefusedThroughLaterStarts(StartCutOff cutOff)
      throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      starts.begin(starts.world, cutOff);
      starts.endLease();
      if (cutOff == StartCutOff.RECORDED) {
        byte[] baseline = starts.redis.admin().dump(starts.metaKey);
        starts.redis.admin().del(starts.metaKey);
        starts.assertRefusedUnchanged(starts.world);
        starts.redis.admin().restore(starts.metaKey, 0, baseline);
      }

      // The second row records the baseline even when the first writer could not.
      var second = starts.begin(starts.world, StartCutOff.ROW);
      assertThat(starts.redis.admin().del(starts.metaKey)).isEqualTo(1L);
      starts.assertRefusedUnchanged(starts.world);
      assertThatThrownBy(() ->
              starts
                  .owner(second.transitionId(), starts.world)
                  .installForTransition(second.transitionId(), starts.world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(starts.phase(second)).isEqualTo("PREPARED");
      assertThat(starts.redis.admin().type(starts.metaKey)).isEqualTo("none");
      assertThat(starts.redis.admin().type(starts.leaseKey)).isEqualTo("none");
      assertThat(starts.status.find(starts.source)).isEmpty();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "changed {0}")
  @org.junit.jupiter.params.provider.CsvSource({
    "first_timeline_operation_id,99999999-9999-4999-8999-999999999999",
    "first_timeline_source_digest,9999999999999999999999999999999999999999999999999999999999999999",
    "region_epoch,2",
    "current_tick_id,0",
    "current_tick_state,STAGED",
    "current_tick_terminal_at_ms,1",
    "current_tick_batch_id,99999999-9999-4999-8999-999999999999",
    "current_tick_effect_count,1"
  })
  void onlyTheUntouchedBaselineOfAnUnfinishedStartIsReplaced(String field, String value)
      throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      starts.begin(starts.world, StartCutOff.REDIS_WRITE);
      starts.endLease();
      starts.redis.admin().hset(starts.metaKey, ascii(field), ascii(value));
      starts.assertRefusedUnchanged(starts.world);
    }
  }

  @Test
  void ownedRegionWithAnEmptyRedisIsNeverStartedAgain() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      starts.play(starts.world);
      starts.redis.admin().del(starts.leaseKey, starts.metaKey);
      starts.assertRefusedUnchanged(starts.world);
      assertThatThrownBy(() ->
              starts
                  .schema
                  .dsl()
                  .execute(
                      "UPDATE game_session_region_timeline_preparation SET phase = 'SUPERSEDED',"
                          + " executor_fence = NULL"))
          .hasMessageContaining("A region with an owner keeps its start");
    }
  }

  @Test
  void onlyTheExactClaimRecordsItsBaselineAndAReplacedOneNever() throws Exception {
    try (FirstStarts starts = FirstStarts.open()) {
      var first = starts.begin(starts.world, StartCutOff.REDIS_WRITE);
      assertThatThrownBy(() -> starts.record(first, UUID.randomUUID()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(starts.phase(first)).isEqualTo("INITIALIZING");
      starts.endLease();
      starts.begin(starts.world, StartCutOff.ROW);

      assertThatThrownBy(() -> starts.record(first, first.claimGeneration()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(starts.phase(first)).isEqualTo("SUPERSEDED");
      assertThat(starts.status.beginInitialTimeline(first.preparation(), NOW)).isEmpty();
      assertThatThrownBy(() ->
              starts
                  .owner(first.transitionId(), starts.world)
                  .installForTransition(first.transitionId(), starts.world.request()))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  private record UnfinishedStart(
      UUID transitionId,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      UUID claimGeneration,
      String leaseTokenCorrelation) {}

  /** First starts of one region, each by its own PLAY attempt and with a new owner process. */
  private static final class FirstStarts implements AutoCloseable {
    private final TestSchema schema;
    private final RedisFixture redis;
    private final WorldFixture world;
    private final CanonicalGameplayRegionRuntimeStatusRepository status;
    private final CanonicalGameplayRegionLeaseRedisOwner redisOwner;
    private final ControlledStableIncarnationSource incarnations =
        new ControlledStableIncarnationSource();
    private final CanonicalGameplayRegionRuntimeStatusRepository.Source source;
    private final byte[] leaseKey;
    private final byte[] metaKey;

    private FirstStarts(TestSchema schema, RedisFixture redis, WorldFixture world) {
      this.schema = schema;
      this.redis = redis;
      this.world = world;
      this.status = new CanonicalGameplayRegionRuntimeStatusRepository(schema.dsl());
      this.redisOwner = redis.owner();
      this.source = source(world.originalEvidence());
      this.leaseKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      this.metaKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
    }

    static FirstStarts open() throws Exception {
      PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
      return new FirstStarts(newTestSchema(), RedisFixture.open(), WorldFixture.open());
    }

    WorldFixture otherPlayer() {
      return new WorldFixture(
          world.originalEvidence(),
          world.request().toBuilder()
              .setCanonicalAccountUuid(UUID.randomUUID().toString())
              .setCharacterUuid(UUID.randomUUID().toString())
              .build());
    }

    private static CanonicalGameplayBindingProvisionalCasEvidence binding(
        WorldFixture player, UUID transitionId) {
      return provisionalEvidence(
          player.request(),
          UUID.fromString(player.request().getExpectedTarget().getCanonicalTenantUuid()),
          BigInteger.ONE,
          transitionId);
    }

    /** Runs a start up to one durable step and then forgets it, as a dead process would. */
    UnfinishedStart begin(WorldFixture player, StartCutOff cutOff) {
      UUID transitionId = UUID.randomUUID();
      var incarnation =
          incarnations.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var lineage = status.findStartLineage(source);
      var preparation =
          status.prepareInitialTimeline(
              binding(player, transitionId),
              player.request(),
              player.resolver().resolve(player.request()),
              source,
              incarnation,
              lineage.starts().isEmpty()
                  ? redisOwner.requireTimelineAbsent(source, incarnation)
                  : redisOwner.requireReplaceableStart(source, incarnation, lineage),
              NOW);
      if (cutOff == StartCutOff.ROW) {
        return new UnfinishedStart(transitionId, preparation, null, null);
      }
      if (cutOff == StartCutOff.CLAIM) {
        var permit = status.beginInitialTimeline(preparation, NOW).orElseThrow();
        return new UnfinishedStart(transitionId, preparation, permit.generation(), null);
      }
      UnfinishedStart started;
      try (var session =
          redisOwner.prepareTimelineInitialization(
              preparation,
              status.findStartLineage(source),
              Duration.ofSeconds(30),
              runtimeIdentity("unfinished-start"))) {
        var permit = status.beginInitialTimeline(preparation, NOW).orElseThrow();
        var grant = session.initialize(permit);
        started =
            new UnfinishedStart(
                transitionId, preparation, permit.generation(), grant.tokenCorrelation());
      }
      if (cutOff == StartCutOff.RECORDED) record(started, started.claimGeneration());
      return started;
    }

    void record(UnfinishedStart start, UUID claimGeneration) {
      var preparation = start.preparation();
      status.markRedisInitialized(
          preparation,
          claimGeneration,
          start.leaseTokenCorrelation(),
          CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
              preparation.tenantRegionTag(), preparation.operationId(), preparation.sourceDigest()),
          NOW);
    }

    CanonicalGameplayRegionLeaseOwner owner(UUID transitionId, WorldFixture player) {
      var inventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      var binding = binding(player, transitionId);
      when(inventory.readProvisionalCasEvidence(transitionId)).thenReturn(binding);
      return ownerWithLiveClock(
          inventory, status, redisOwner, player, "play-" + transitionId, incarnations);
    }

    UUID play(WorldFixture player) {
      UUID transitionId = UUID.randomUUID();
      owner(transitionId, player).installForTransition(transitionId, player.request());
      return transitionId;
    }

    /** The write that a timed-out first call may still deliver, inside its own cut-off. */
    long lateWrite(UnfinishedStart start) throws Exception {
      return lateWrite(start, null);
    }

    long lateWrite(UnfinishedStart start, UnfinishedStart replaced) throws Exception {
      try (InputStream input =
          getClass()
              .getClassLoader()
              .getResourceAsStream("redis/lua/game-session-region-timeline-initialize.lua")) {
        long now = redisTimeMillis(redis.admin());
        return redis
            .admin()
            .<Long>eval(
                input.readAllBytes(),
                ScriptOutputType.INTEGER,
                new byte[][] {leaseKey, metaKey},
                ascii("gs_region_timeline_init/v5"),
                ascii("INITIALIZE"),
                ascii(UUID.randomUUID().toString()),
                ascii("1"),
                ascii(start.preparation().operationId().toString()),
                ascii(start.preparation().sourceDigest()),
                ascii("30000"),
                ascii("-1"),
                ascii(replaced == null ? "" : replaced.preparation().operationId().toString()),
                ascii(replaced == null ? "" : replaced.preparation().sourceDigest()),
                ascii(Long.toString(now + 20_000L)),
                ascii("1"),
                ascii(Long.toString(now + 30_000L)));
      }
    }

    void endLease() {
      assertThat(redis.admin().del(leaseKey)).isEqualTo(1L);
    }

    String phase(UnfinishedStart start) {
      return schema
          .dsl()
          .fetchSingle(
              "SELECT phase FROM game_session_region_timeline_preparation"
                  + " WHERE initialization_operation_id = ?",
              start.preparation().operationId())
          .get(0, String.class);
    }

    void assertInstalled(UUID transitionId) {
      var row =
          schema
              .dsl()
              .fetchSingle(
                  "SELECT * FROM game_session_region_timeline_preparation"
                      + " WHERE phase <> 'SUPERSEDED'");
      assertThat(row.get("transition_id", UUID.class)).isEqualTo(transitionId);
      assertThat(row.get("phase", String.class)).isEqualTo("INSTALLED");
      assertThat(status.find(source)).isPresent();
      assertThat(redis.admin().type(leaseKey)).isEqualTo("string");
      assertThat(redis.admin().hget(metaKey, ascii("first_timeline_operation_id")))
          .containsExactly(ascii(row.get("initialization_operation_id", UUID.class).toString()));
    }

    void assertRefusedUnchanged(WorldFixture player) {
      String rows = "SELECT * FROM game_session_region_timeline_preparation ORDER BY transition_id";
      String before = schema.dsl().fetch(rows).formatJSON();
      byte[] baseline = redis.admin().dump(metaKey);
      byte[] lease = redis.admin().dump(leaseKey);
      // DUMP leaves out when a key expires.
      long baselineExpiry = redis.admin().pexpiretime(metaKey);
      long leaseExpiry = redis.admin().pexpiretime(leaseKey);
      assertThatThrownBy(() -> play(player)).isInstanceOf(IllegalStateException.class);
      assertThat(schema.dsl().fetch(rows).formatJSON()).isEqualTo(before);
      assertThat(redis.admin().dump(metaKey)).isEqualTo(baseline);
      assertThat(redis.admin().dump(leaseKey)).isEqualTo(lease);
      assertThat(redis.admin().pexpiretime(metaKey)).isEqualTo(baselineExpiry);
      assertThat(redis.admin().pexpiretime(leaseKey)).isEqualTo(leaseExpiry);
    }

    @Override
    public void close() {
      redis.close();
      dropSchema(schema.schema());
    }
  }

  private static CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation prepareTimeline(
      CanonicalGameplayRegionRuntimeStatusRepository repository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      WorldFixture world,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
    return repository.prepareInitialTimeline(
        evidence,
        world.request(),
        world.resolver().resolve(world.request()),
        source,
        incarnation,
        redisOwner.requireTimelineAbsent(source, incarnation),
        NOW);
  }

  private static UUID initializationClaim(DSLContext dsl, UUID operationId) {
    return dsl.fetchSingle(
            "SELECT initialization_claim_generation FROM game_session_region_timeline_preparation"
                + " WHERE initialization_operation_id = ?",
            operationId)
        .get(0, UUID.class);
  }

  private static long timelineCommandCutoff(RedisCommand<?, ?, ?> command) {
    String arguments = command.getArgs().toCommandString();
    String lastArgument = arguments.substring(arguments.lastIndexOf(' ') + 1);
    assertThat(lastArgument).matches("value<[0-9]+>");
    return Long.parseLong(lastArgument.substring("value<".length(), lastArgument.length() - 1));
  }

  @SuppressWarnings("unchecked")
  private static RedisClient delayFinalMovementLeaseRead(
      RedisFixture redis, AtomicBoolean armed, AtomicInteger reads, AtomicLong positiveReply) {
    RedisClient client = redis.ownerClient();
    var delayedClient = mock(RedisClient.class, delegatesTo(client));
    doAnswer(
            invocation -> {
              RedisURI uri = invocation.getArgument(1);
              return client
                  .connectAsync(ByteArrayCodec.INSTANCE, uri)
                  .thenApply(connection -> {
                    var commands = connection.async();
                    var delayedCommands =
                        (RedisAsyncCommands<byte[], byte[]>)
                            mock(RedisAsyncCommands.class, delegatesTo(commands));
                    doAnswer(
                            call -> {
                              String sha = call.getArgument(0);
                              ScriptOutputType output = call.getArgument(1);
                              byte[][] keys = (byte[][]) call.getRawArguments()[2];
                              byte[][] arguments = (byte[][]) call.getRawArguments()[3];
                              String schema = new String(arguments[0], StandardCharsets.US_ASCII);
                              boolean finalRead =
                                  armed.get()
                                      && (schema.equals("gs_region_lease/v1")
                                          || schema.equals("gs_region_lease_read_ttl/v1"))
                                      && reads.incrementAndGet() == 2;
                              if (!finalRead)
                                return commands.<Long>evalsha(sha, output, keys, arguments);
                              // Narrow the same actual key immediately before the final physical
                              // READ.
                              // Deliver its genuine positive reply only after that key has expired.
                              assertThat(redis.admin().pexpire(keys[0], 500L)).isTrue();
                              var sampled = commands.<Long>evalsha(sha, output, keys, arguments);
                              var delayed =
                                  sampled.thenApplyAsync(
                                      reply -> {
                                        positiveReply.set(reply);
                                        return reply;
                                      },
                                      CompletableFuture.delayedExecutor(
                                          1_000L, TimeUnit.MILLISECONDS));
                              var result = (RedisFuture<Long>) mock(RedisFuture.class);
                              when(result.get(anyLong(), any(TimeUnit.class)))
                                  .thenAnswer(wait ->
                                      delayed
                                          .toCompletableFuture()
                                          .get(
                                              wait.getArgument(0, Long.class),
                                              wait.getArgument(1, TimeUnit.class)));
                              when(result.cancel(anyBoolean()))
                                  .thenAnswer(cancel ->
                                      delayed
                                          .toCompletableFuture()
                                          .cancel(cancel.getArgument(0, Boolean.class)));
                              return result;
                            })
                        .when(delayedCommands)
                        .<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
                    var delayedConnection =
                        (StatefulRedisConnection<byte[], byte[]>)
                            mock(StatefulRedisConnection.class, delegatesTo(connection));
                    doReturn(delayedCommands).when(delayedConnection).async();
                    return delayedConnection;
                  });
            })
        .when(delayedClient)
        .connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class));
    return delayedClient;
  }

  @SuppressWarnings("unchecked")
  private static RedisClient delayFirstRedisTimeReply(RedisClient client) {
    var delayedClient = mock(RedisClient.class, delegatesTo(client));
    var firstTime = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              RedisURI uri = invocation.getArgument(1);
              return client
                  .connectAsync(ByteArrayCodec.INSTANCE, uri)
                  .thenApply(connection -> {
                    var commands = connection.async();
                    var delayedCommands =
                        (RedisAsyncCommands<byte[], byte[]>)
                            mock(RedisAsyncCommands.class, delegatesTo(commands));
                    doAnswer(
                            ignored -> {
                              var sample = commands.time();
                              if (!firstTime.compareAndSet(true, false)) return sample;
                              // Deliver the unmodified Redis TIME sample only after transport
                              // delay.
                              // The owner then projects the shorter remaining native budget onto
                              // it.
                              var delayed =
                                  sample.thenApplyAsync(
                                      reply -> reply,
                                      CompletableFuture.delayedExecutor(
                                          1_500, TimeUnit.MILLISECONDS));
                              var result = (RedisFuture<List<byte[]>>) mock(RedisFuture.class);
                              when(result.get(anyLong(), any(TimeUnit.class)))
                                  .thenAnswer(wait ->
                                      delayed
                                          .toCompletableFuture()
                                          .get(
                                              wait.getArgument(0, Long.class),
                                              wait.getArgument(1, TimeUnit.class)));
                              when(result.cancel(anyBoolean()))
                                  .thenAnswer(cancel ->
                                      delayed
                                          .toCompletableFuture()
                                          .cancel(cancel.getArgument(0, Boolean.class)));
                              return result;
                            })
                        .when(delayedCommands)
                        .time();
                    var delayedConnection =
                        (StatefulRedisConnection<byte[], byte[]>)
                            mock(StatefulRedisConnection.class, delegatesTo(connection));
                    doReturn(delayedCommands).when(delayedConnection).async();
                    return delayedConnection;
                  });
            })
        .when(delayedClient)
        .connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class));
    return delayedClient;
  }

  private static void awaitRedisTimelineCutoff(
      io.lettuce.core.api.sync.RedisCommands<byte[], byte[]> admin, long cutoff) {
    assertThat(cutoff).as("actual install budget cutoff").isPositive();
    long stopWaiting = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    long observed = redisTimeMillis(admin);
    try {
      while (observed < cutoff && System.nanoTime() < stopWaiting) {
        Thread.sleep(10);
        observed = redisTimeMillis(admin);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
    assertThat(observed).as("physical Redis TIME at INITIALIZE").isGreaterThanOrEqualTo(cutoff);
  }

  private static long redisTimeMillis(
      io.lettuce.core.api.sync.RedisCommands<byte[], byte[]> admin) {
    var time = admin.time();
    return Long.parseLong(new String(time.get(0), StandardCharsets.US_ASCII)) * 1_000L
        + Long.parseLong(new String(time.get(1), StandardCharsets.US_ASCII)) / 1_000L;
  }

  @Test
  void freshDeadlineDoesNotReplaceExpiredOriginalGrantFromRetainedMetadata() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var repository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
      var redisOwner = redis.owner();
      WorldFixture world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(
              repository,
              redisOwner,
              world,
              provisionalEvidence(world.request()),
              source,
              incarnation);
      assertThat(repository.beginInitialTimeline(preparation, NOW)).isPresent();
      assertThat(repository.beginInitialTimeline(preparation, NOW)).isEmpty();

      byte[] metaKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      byte[] leaseKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      // Represent a retained epoch-one baseline after its lease is no longer present.
      redis.admin().hset(metaKey, ascii("region_epoch"), ascii("1"));
      redis.admin().hset(metaKey, ascii("current_tick_id"), ascii("-1"));
      redis.admin().hset(metaKey, ascii("current_tick_state"), ascii("APPLIED"));
      redis
          .admin()
          .hset(
              metaKey,
              ascii("first_timeline_operation_id"),
              ascii(preparation.operationId().toString()));
      redis
          .admin()
          .hset(metaKey, ascii("first_timeline_source_digest"), ascii(preparation.sourceDigest()));
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      long redisBefore = redisTimeMillis(redis.admin());
      // A fresh, bounded operation still cannot replace an expired original grant.
      var initializationNow = Instant.ofEpochMilli(redisBefore).plusSeconds(60);
      var initializationClock = Clock.fixed(initializationNow, ZoneOffset.UTC);
      var deadline = initializationNow.toEpochMilli() + 10_000L;
      byte[] originalMetadata = redis.admin().dump(metaKey);
      assertThat(redis.admin().pttl(metaKey)).isEqualTo(-1L);
      // Use the claimed INITIALIZING row: a PREPARED object would be refused before INITIALIZE.
      var initializing = repository.findTimelinePreparation(source).orElseThrow();
      assertThat(initializing.phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INITIALIZING);
      var evalshaResults = new java.util.concurrent.CopyOnWriteArrayList<Object>();
      var evalshaObserver =
          new CommandListener() {
            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              if (event.getCommand().getType() == CommandType.EVALSHA) {
                evalshaResults.add(event.getCommand().getOutput().get());
              }
            }
          };
      redis.ownerClient().addListener(evalshaObserver);
      try {
        assertThatThrownBy(() ->
                initializeTimelineWithoutCreationPermission(
                    redisOwner.forHandoffDeadline(initializationClock, deadline),
                    initializing,
                    "replacement"))
            .isInstanceOf(IllegalStateException.class);
        // PROBE, then the INITIALIZE itself, which refuses (0) without the original grant.
        // Lettuce wakes the caller just before it reports the command to listeners.
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(evalshaResults).containsExactly(0L, 0L));
      } finally {
        redis.ownerClient().removeListener(evalshaObserver);
      }
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      assertThat(redis.admin().dump(metaKey)).containsExactly(originalMetadata);
      assertThat(redis.admin().pttl(metaKey)).isEqualTo(-1L);
      assertThat(repository.findTimelinePreparation(source).orElseThrow().phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INITIALIZING);
      assertThat(repository.beginInitialTimeline(preparation, NOW)).isEmpty();
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void timelinePreflightFailuresLeavePreparedPermissionAndAllowLaterFirstClaim() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
      var validRedisOwner = redis.owner();
      WorldFixture world = WorldFixture.open();
      var incarnationSource = new ControlledStableIncarnationSource();
      var bindingEvidence = provisionalEvidence(world.request());
      var bindingInventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(bindingInventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(bindingEvidence);
      var source = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
      var preparation =
          prepareTimeline(
              statusRepository, validRedisOwner, world, bindingEvidence, source, incarnation);
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      var deadlineBoundRedisOwner =
          validRedisOwner.forHandoffDeadline(
              Clock.systemUTC(), System.currentTimeMillis() + 10_000L);
      redis.setOwnerTimeAllowed(false);
      try {
        assertThatThrownBy(() ->
                deadlineBoundRedisOwner.prepareTimelineInitialization(
                    preparation,
                    Duration.ofSeconds(30),
                    runtimeIdentity("time-denied-during-probe")))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("NOPERM")
            .hasStackTraceContaining("time");
        assertPreparedTimelineUnchanged(
            testSchema.dsl(), statusRepository, redis, source, preparation);
      } finally {
        redis.setOwnerTimeAllowed(true);
      }
      try (CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization session =
          deadlineBoundRedisOwner.prepareTimelineInitialization(
              preparation,
              Duration.ofSeconds(30),
              runtimeIdentity("time-granted-after-probe-refusal"))) {
        assertThat(session).isNotNull();
      }
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      for (CommandType write : List.of(CommandType.HSET, CommandType.SET)) {
        var probeResult = new CompletableFuture<Object>();
        var probeObserver =
            new CommandListener() {
              @Override
              public void commandSucceeded(CommandSucceededEvent event) {
                var command = event.getCommand();
                if (command.getType() == CommandType.EVALSHA
                    && command.getArgs().toCommandString().contains("value<PROBE>")) {
                  probeResult.complete(command.getOutput().get());
                }
              }
            };
        var caseOwner =
            validRedisOwner.forHandoffDeadline(
                Clock.systemUTC(), System.currentTimeMillis() + 10_000L);
        redis.setOwnerCommandAllowed(write, false);
        redis.ownerClient().addListener(probeObserver);
        try {
          assertThatThrownBy(() ->
                  caseOwner.prepareTimelineInitialization(
                      preparation,
                      Duration.ofSeconds(30),
                      runtimeIdentity("write-denied-during-probe")))
              .isInstanceOf(IllegalStateException.class);
          assertThat(probeResult.get(2, TimeUnit.SECONDS))
              .as("ACL refusal for %s", write)
              .isEqualTo(-4L);
          assertPreparedTimelineUnchanged(
              testSchema.dsl(), statusRepository, redis, source, preparation);
        } finally {
          redis.ownerClient().removeListener(probeObserver);
          redis.setOwnerCommandAllowed(write, true);
        }
      }

      var missingDescriptorOwner =
          owner(
              bindingInventory,
              statusRepository,
              new CanonicalGameplayRegionLeaseRedisOwner(
                  redis.ownerClient(),
                  RedisFixture.clientUri(PRINCIPAL, PASSWORD),
                  RedisScriptCatalog.fromContributions(List.of())),
              world,
              "missing-descriptor",
              incarnationSource);
      assertThatThrownBy(
              () -> missingDescriptorOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      var unavailableUri =
          RedisURI.Builder.redis("127.0.0.1", 1).withTimeout(Duration.ofMillis(250)).build();
      RedisClient unavailableClient = PinnedRedisClient.create(unavailableUri);
      unavailableClient.setOptions(ClientOptions.builder().autoReconnect(false).build());
      try {
        var connectionFailureOwner =
            owner(
                bindingInventory,
                statusRepository,
                new CanonicalGameplayRegionLeaseRedisOwner(
                    unavailableClient, unavailableUri, redis.catalog()),
                world,
                "connection-refused",
                incarnationSource);
        assertThatThrownBy(
                () -> connectionFailureOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        unavailableClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      }
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      String wrongPrincipal = "gamesession_coord_wrong";
      String wrongPassword = UUID.randomUUID().toString();
      RedisClient wrongPrincipalClient =
          redis.additionalClient(wrongPrincipal, wrongPassword, true);
      var principalFailureOwner =
          owner(
              bindingInventory,
              statusRepository,
              new CanonicalGameplayRegionLeaseRedisOwner(
                  wrongPrincipalClient,
                  RedisFixture.clientUri(wrongPrincipal, wrongPassword),
                  redis.catalog()),
              world,
              "wrong-principal",
              incarnationSource);
      assertThatThrownBy(
              () -> principalFailureOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      redis.setOwnerScriptLoadAllowed(false);
      try {
        var scriptLoadFailureOwner =
            owner(
                bindingInventory,
                statusRepository,
                validRedisOwner,
                world,
                "script-load-denied",
                incarnationSource);
        assertThatThrownBy(
                () -> scriptLoadFailureOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        redis.setOwnerScriptLoadAllowed(true);
      }
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);

      // The second World read follows Redis preflight and precedes the SQL permission claim.
      world.setAfterRead(2, incarnationSource::changeRecoveryEvidence);
      var preClaimDependencyFailureOwner =
          owner(
              bindingInventory,
              statusRepository,
              validRedisOwner,
              world,
              "preclaim-dependency-drift",
              incarnationSource);
      assertThatThrownBy(() ->
              preClaimDependencyFailureOwner.installForTransition(TRANSITION_ID, world.request()))
          .isInstanceOf(IllegalStateException.class);
      assertPreparedTimelineUnchanged(
          testSchema.dsl(), statusRepository, redis, source, preparation);
      world.resetReads();
      incarnationSource.restoreRecoveryEvidence();

      var validOwner =
          owner(
              bindingInventory,
              statusRepository,
              validRedisOwner,
              world,
              "valid-after-preflight-refusal",
              incarnationSource);
      var installation = validOwner.installForTransition(TRANSITION_ID, world.request());
      assertThat(installation).isNotNull();
      assertThat(statusRepository.findTimelinePreparation(source).orElseThrow().phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED);
      String leaseKey =
          CanonicalGameplayRegionRedisKeys.lease(
              source.tenantId(), source.gameInstanceId(), source.regionId());
      String metaKey =
          CanonicalGameplayRegionRedisKeys.meta(
              source.tenantId(), source.gameInstanceId(), source.regionId());
      assertThat(redis.admin().type(ascii(leaseKey))).isEqualTo("string");
      assertThat(redis.admin().type(ascii(metaKey))).isEqualTo("hash");
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void initializingBeforeRedisExecutionRetainsEvidenceAndRefusesRepeatedOwnerRetry()
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (RedisFixture redis = RedisFixture.open()) {
      var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(testSchema.dsl());
      var redisOwner = redis.owner();
      // World, provisional binding and stable-incarnation authority are controlled inputs;
      // PostgreSQL preparation, the Redis absence probe and subsequent region owner are actual.
      WorldFixture world = WorldFixture.open();
      var bindingEvidence = provisionalEvidence(world.request());
      var bindingInventory = mock(CanonicalGameplayBindingInventoryRepository.class);
      when(bindingInventory.readProvisionalCasEvidence(TRANSITION_ID)).thenReturn(bindingEvidence);
      var incarnationSource = new ControlledStableIncarnationSource();
      var qualifiedSource = source(world.originalEvidence());
      var incarnation =
          incarnationSource.readCurrent(
              CanonicalGameplayRegionIncarnationSource.RegionScope.from(qualifiedSource));
      byte[] leaseKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  qualifiedSource.tenantId(),
                  qualifiedSource.gameInstanceId(),
                  qualifiedSource.regionId()));
      byte[] metaKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  qualifiedSource.tenantId(),
                  qualifiedSource.gameInstanceId(),
                  qualifiedSource.regionId()));
      var preparation =
          prepareTimeline(
              statusRepository, redisOwner, world, bindingEvidence, qualifiedSource, incarnation);
      assertThat(preparation.phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.PREPARED);
      assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
      assertThat(redis.admin().type(metaKey)).isEqualTo("none");

      // Model process loss after the SQL commit but before any INITIALIZE Redis call.
      var permit = statusRepository.beginInitialTimeline(preparation, NOW).orElseThrow();
      assertThat(
              testSchema
                  .dsl()
                  .fetchSingle(
                      "SELECT initialization_claim_generation"
                          + " FROM game_session_region_timeline_preparation WHERE transition_id = ?",
                      TRANSITION_ID)
                  .get(0, UUID.class))
          .isEqualTo(permit.generation());
      var initializing = statusRepository.findTimelinePreparation(qualifiedSource).orElseThrow();
      assertThat(initializing.phase())
          .isEqualTo(
              CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INITIALIZING);
      assertThat(initializing.operationId()).isEqualTo(preparation.operationId());
      assertThat(initializing.sourceDigest()).isEqualTo(preparation.sourceDigest());
      assertThat(initializing.source()).isEqualTo(qualifiedSource);
      String retainedSqlImage =
          testSchema
              .dsl()
              .fetch(
                  "SELECT * FROM game_session_region_timeline_preparation WHERE transition_id = ?",
                  TRANSITION_ID)
              .formatJSON();
      var retryOwner =
          owner(
              bindingInventory,
              statusRepository,
              redisOwner,
              world,
              "retry-after-initializing-commit",
              incarnationSource);
      for (int retry = 0; retry < 2; retry++) {
        assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
        assertThat(redis.admin().type(metaKey)).isEqualTo("none");
        assertThat(statusRepository.beginInitialTimeline(initializing, NOW)).isEmpty();
        assertThatThrownBy(() -> retryOwner.installForTransition(TRANSITION_ID, world.request()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Canonical Game Session region lease is unavailable")
            .satisfies(failure -> assertThat(failure.getCause()).isNull());
        assertThat(redis.admin().type(leaseKey)).isEqualTo("none");
        assertThat(redis.admin().type(metaKey)).isEqualTo("none");
        assertThat(statusRepository.find(qualifiedSource)).isEmpty();
        assertThat(
                testSchema
                    .dsl()
                    .fetch(
                        "SELECT * FROM game_session_region_timeline_preparation WHERE transition_id"
                            + " = ?",
                        TRANSITION_ID)
                    .formatJSON())
            .isEqualTo(retainedSqlImage);
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void bridgeSqlPhasesWaitForRuntimeBeforeLockingTransition() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (var compositionPool = newCompositionPool(schema)) {
      var compositionDsl = DSL.using(compositionPool, SQLDialect.POSTGRES);
      try (RedisFixture redis = RedisFixture.open()) {
        redis.admin().flushdb();
      }
      var target =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              schema.dataSource(), UUID.randomUUID(), "firemud");
      WorldFixture world = WorldFixture.open(target);
      var observed =
          new java.util.EnumMap<
              CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhase, Boolean>(
              CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhase.class);
      try (var entity = EntityReferenceFixture.open()) {
        var proof =
            CanonicalGameplayRegionOwnerCompositionFixture.installAndBridgeWithSqlPhaseRunner(
                compositionDsl,
                REDIS.getHost(),
                REDIS.getMappedPort(REDIS_PORT),
                world.request(),
                target.playableTarget(),
                world.resolver(),
                entity.client(),
                new CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhaseRunner() {
                  @Override
                  public <T> T run(
                      CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhase phase,
                      Supplier<T> action) {
                    T result = runBridgePhaseAgainstRuntimeHolder(schema, target, action);
                    observed.put(phase, true);
                    return result;
                  }
                });
        assertThat(proof.exactLostReplyRetry()).isTrue();
      }
      assertThat(observed.keySet())
          .containsExactlyInAnyOrder(
              CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhase.PREPARE,
              CanonicalGameplayRegionOwnerCompositionFixture.BridgeSqlPhase.ACKNOWLEDGE);
    } finally {
      dropSchema(schema.schema());
    }
  }

  private static <T> T runBridgePhaseAgainstRuntimeHolder(
      TestSchema schema,
      CanonicalGameplayBindingRuntimeTestFixtures.RuntimeTarget target,
      Supplier<T> action) {
    CompletableFuture<T> bridge = null;
    try (Connection holder = schema.dataSource().getConnection()) {
      holder.setAutoCommit(false);
      DSLContext held = DSL.using(holder, SQLDialect.POSTGRES);
      held.execute("SET LOCAL lock_timeout = '3s'");
      int holderPid = held.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      assertThat(
              held.fetchOne(
                  "SELECT id FROM game_instances WHERE tenant_id = ? AND id = ?"
                      + " AND game_instance_uuid = ? FOR UPDATE",
                  target.gameSessionTenantId(),
                  target.gameInstanceId(),
                  target.gameInstanceUuid()))
          .isNotNull();
      bridge = CompletableFuture.supplyAsync(action);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      Integer waitingPid = null;
      while (System.nanoTime() < deadline && waitingPid == null) {
        Record waiter =
            schema
                .dsl()
                .fetchOne(
                    "SELECT pid FROM pg_stat_activity WHERE pid <> pg_backend_pid()"
                        + " AND ? = ANY(pg_blocking_pids(pid))"
                        + " AND query LIKE '%game_instances%' LIMIT 1",
                    holderPid);
        if (waiter != null) {
          waitingPid = waiter.get("pid", Integer.class);
        } else {
          Thread.sleep(10L);
        }
      }
      assertThat(waitingPid).as("bridge waits on exact runtime holder").isNotNull();
      assertThat(bridge.isDone()).isFalse();
      // V34.2 takes the transition row in this runtime UPDATE trigger. It must complete while
      // the bridge is blocked on our runtime row, before the holder releases that row.
      assertThat(
              held.execute(
                  "UPDATE game_instances SET status = status WHERE tenant_id = ? AND id = ?"
                      + " AND game_instance_uuid = ?",
                  target.gameSessionTenantId(),
                  target.gameInstanceId(),
                  target.gameInstanceUuid()))
          .isEqualTo(1);
      holder.commit();
      return bridge.get(10, TimeUnit.SECONDS);
    } catch (Exception | AssertionError failure) {
      if (bridge != null) bridge.cancel(true);
      throw new AssertionError("Bridge/runtime lock-order proof failed", failure);
    }
  }

  @Test
  void accountMemberAcknowledgementAfterRegionBridgePreservesOriginalBridgeEvidence()
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (var compositionPool = newCompositionPool(testSchema)) {
      var compositionDsl = DSL.using(compositionPool, SQLDialect.POSTGRES);
      // The shared test Redis container may have state from the sibling owner test.
      try (RedisFixture redis = RedisFixture.open()) {
        redis.admin().flushdb();
      }
      // This local candidate-launch source is created through the real Game Session owners;
      // its upstream publication inputs remain controlled test evidence.
      var runtimeTarget =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              testSchema.dataSource(), UUID.randomUUID(), "firemud");
      WorldFixture world = WorldFixture.open(runtimeTarget);
      CanonicalPlayableTarget currentTarget = runtimeTarget.playableTarget();
      // World and Entity responses are controlled fixtures; region and Account owners are actual.
      try (var entitySource = EntityReferenceFixture.open()) {
        CanonicalGameplayRegionOwnerCompositionFixture.MemberRepairProof proof =
            CanonicalGameplayRegionOwnerCompositionFixture.installAndBridgeThenRepairAccountMember(
                compositionDsl,
                REDIS.getHost(),
                REDIS.getMappedPort(REDIS_PORT),
                world.request(),
                currentTarget,
                world.resolver(),
                entitySource.client());

        assertThat(proof.regionBridge().exactLostReplyRetry()).isTrue();
        UUID transitionId = proof.regionBridge().transitionId();
        var retainedPlacement =
            testSchema
                .dsl()
                .fetchSingle(
                    "SELECT movement_placement_request"
                        + " FROM game_session_canonical_binding_region_bridge_obligation WHERE transition_id = ?",
                    transitionId)
                .get(0, byte[].class);
        assertThat(retainedPlacement).containsExactly(world.request().toByteArray());
        assertThatThrownBy(() ->
                testSchema
                    .dsl()
                    .execute(
                        "UPDATE game_session_canonical_binding_region_bridge_obligation"
                            + " SET movement_placement_request = NULL WHERE transition_id = ?",
                        transitionId))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining("Movement placement selector is retained");
        assertThat(proof.memberAcknowledgement().schemaVersion()).isEqualTo(2);
        assertThat(proof.memberAcknowledgement().transitionId())
            .isEqualTo(proof.regionBridge().transitionId());
        assertThat(proof.memberAcknowledgement().readback().member())
            .isEqualTo(proof.memberAcknowledgement().operation().member());
        assertThat(proof.memberAcknowledgedInventoryRevision())
            .isEqualTo(proof.regionAcknowledgedInventoryRevision().add(BigInteger.ONE));
        assertThat(proof.sharedRevisionPropagated()).isTrue();
        assertThat(proof.regionAcknowledgementEvidenceUnchanged()).isTrue();
        assertThat(proof.physicalBridgeEvidenceUnchanged()).isTrue();
        assertThat(proof.accountMemberAddedExactly()).isTrue();
        assertThat(proof.accountControlStatePreserved()).isTrue();
        assertThat(proof.exactMemberRetryPreservedState()).isTrue();
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void acknowledgedRegionBridgeRefusesCompatibilityTakeoverWithoutMutation() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (var compositionPool = newCompositionPool(testSchema)) {
      try (RedisFixture redis = RedisFixture.open()) {
        redis.admin().flushdb();
      }
      // This local candidate-launch source is created through the real Game Session owners;
      // its upstream publication inputs remain controlled test evidence.
      var runtimeTarget =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              testSchema.dataSource(), UUID.randomUUID(), "firemud");
      WorldFixture world = WorldFixture.open(runtimeTarget);
      try (var entitySource = EntityReferenceFixture.open()) {
        CanonicalGameplayRegionOwnerCompositionFixture.CompatibilityTakeoverProof proof =
            CanonicalGameplayRegionOwnerCompositionFixture
                .installAndBridgeThenCompatibilityTakeoverRefuses(
                    DSL.using(compositionPool, SQLDialect.POSTGRES),
                    REDIS.getHost(),
                    REDIS.getMappedPort(REDIS_PORT),
                    world.request(),
                    runtimeTarget.playableTarget(),
                    world.resolver(),
                    entitySource.client());

        assertThat(proof.acknowledgedBridge().exactLostReplyRetry()).isTrue();
        assertThat(proof.replacementGrantInstalled()).isFalse();
        assertThat(proof.retainedExecutorFence())
            .isEqualTo(proof.acknowledgedBridge().executorFence());
        assertThat(proof.takeoverRefused()).isTrue();
        assertThat(proof.refusalMessage())
            .isEqualTo(CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED);
        assertThat(proof.acknowledgementRowPreserved()).isTrue();
        assertThat(proof.inventoryStatePreserved()).isTrue();
        assertThat(proof.physicalBridgeStatePreserved()).isTrue();
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void movementPlacementUpgradePreservesTheExistingBridgeAndDoesNotInventASelector()
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema("1075");
    try {
      var target =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              schema.dataSource(), UUID.randomUUID(), "firemud");
      var world = WorldFixture.open(target);
      UUID transitionId;
      try (var entity = EntityReferenceFixture.open()) {
        transitionId =
            CanonicalGameplayRegionOwnerCompositionFixture
                .installHistoricalMaterializedRequiredBridge(
                    schema.dsl(),
                    world.request(),
                    target.playableTarget(),
                    world.resolver(),
                    entity.client());
      }
      String from =
          " FROM game_session_canonical_binding_region_bridge_obligation WHERE transition_id = ?";
      String original =
          schema
              .dsl()
              .fetchSingle(
                  "SELECT xmin::text || '/' || to_jsonb(game_session_canonical_binding_region_bridge_obligation)::text"
                      + from,
                  transitionId)
              .get(0, String.class);
      var result =
          regionMigrations(schema.dataSource(), schema.schema()).target("1076").load().migrate();
      assertThat(result.migrationsExecuted).isOne();
      var migrated =
          schema
              .dsl()
              .fetchSingle(
                  "SELECT xmin::text || '/' || (to_jsonb(game_session_canonical_binding_region_bridge_obligation)"
                      + " - 'movement_placement_request')::text, movement_placement_request"
                      + from,
                  transitionId);
      assertThat(migrated.get(0, String.class)).isEqualTo(original);
      assertThat(migrated.get(1, byte[].class)).isNull();
      assertThatThrownBy(() ->
              schema
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_region_bridge_obligation"
                          + " SET movement_placement_request = ? WHERE transition_id = ?",
                      world.request().toByteArray(),
                      transitionId))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Movement placement selector is retained");
    } finally {
      dropSchema(schema.schema());
    }
  }

  /** Physical SQL proof; controlled initialization/grant outcomes do not establish a Redis ACK. */
  @Test
  void createdOriginNativeBridgeRetainsOriginalPurposeAndRejectsSourceSubstitution()
      throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema testSchema = newTestSchema();
    try (var compositionPool = newCompositionPool(testSchema)) {
      var compositionDsl = DSL.using(compositionPool, SQLDialect.POSTGRES);
      try (RedisFixture redis = RedisFixture.open()) {
        redis.admin().flushdb();
      }
      // Reuse the existing controlled launch/lifecycle scaffolding. This does not establish an
      // actual World placement, protected ACTIVE/hold authority, or first OPEN admission.
      var runtimeTarget =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              testSchema.dataSource(), UUID.randomUUID(), "firemud");
      var originalWorld = WorldFixture.open(runtimeTarget);
      var origin =
          PlayerCreatedActorOrigin.newBuilder()
              .setTargetNamespace("firemud")
              .setCreationOperationUuid(UUID.randomUUID().toString())
              .setMutationDigest("2".repeat(64))
              .setTerminalUuid(UUID.randomUUID().toString())
              .setTerminalSha256("3".repeat(64))
              .build();
      var request =
          originalWorld.request().toBuilder()
              .setSchemaVersion(2)
              .clearAssignmentUuid()
              .clearAssignmentIntentDigest()
              .setPlayerCreatedOrigin(origin)
              .build();
      var world = new WorldFixture(originalWorld.originalEvidence(), request);
      // Echo changed selectors as a controlled World transport would; refusal must come from the
      // receiving owner's original-source checks, rather than an unstubbed mock returning null.
      when(world.initialClient.readInitialPlayerLocationRegion(
              org.mockito.ArgumentMatchers.any(CanonicalInitialPlayerLocationRequest.class)))
          .thenAnswer(invocation -> regionResponse(invocation.getArgument(0), world.current.get()));
      assertThat(request.getAssignmentUuid()).isEmpty();
      assertThat(request.getAssignmentIntentDigest()).isEmpty();
      assertThat(origin.getAllFields()).hasSize(5);
      try (var preseeded = EntityReferenceFixture.open();
          var created = CreatedEntityReferenceFixture.open(request)) {
        var proof =
            CanonicalGameplayRegionOwnerCompositionFixture.installCreatedAndBridgeThenCheckSources(
                compositionDsl,
                REDIS.getHost(),
                REDIS.getMappedPort(REDIS_PORT),
                request,
                runtimeTarget.playableTarget(),
                world.resolver(),
                preseeded.client(),
                created.client,
                binding -> {
                  var preparation =
                      testSchema
                          .dsl()
                          .fetchSingle(
                              "SELECT * FROM game_session_region_timeline_preparation WHERE"
                                  + " transition_id = ?",
                              binding.acknowledgement().obligation().transitionId());
                  var obligation =
                      testSchema
                          .dsl()
                          .fetchSingle(
                              "SELECT * FROM"
                                  + " game_session_canonical_binding_region_bridge_obligation WHERE"
                                  + " transition_id = ?",
                              binding.acknowledgement().obligation().transitionId());
                  for (Record row : List.of(preparation, obligation)) {
                    assertThat(row.get("assignment_uuid")).isNull();
                    assertThat(row.get("assignment_intent_digest")).isNull();
                    assertThat(
                            CanonicalPlayerCreatedRuntimeReferenceEvidence.originFromStoredJson(
                                row.get("entity_created_origin", String.class)))
                        .isEqualTo(origin);
                  }
                  assertThat(preparation.get("initialization_operation_id", UUID.class))
                      .isNotEqualTo(UUID.fromString(origin.getCreationOperationUuid()))
                      .isNotEqualTo(UUID.fromString(request.getPlacementOperationUuid()))
                      .isNotEqualTo(obligation.get("bridge_operation_id", UUID.class));
                  assertThat(obligation.get("bridge_operation_id", UUID.class))
                      .isNotEqualTo(UUID.fromString(origin.getCreationOperationUuid()))
                      .isNotEqualTo(UUID.fromString(request.getPlacementOperationUuid()));
                  assertThat(request.getPlacementOperationUuid())
                      .isNotEqualTo(origin.getCreationOperationUuid());
                  assertThat(obligation.get("status", String.class)).isEqualTo("ACKNOWLEDGED");
                  assertThat(obligation.get("movement_placement_request", byte[].class))
                      .containsExactly(request.toByteArray());
                  assertThat(obligation.get("redis_readback_digest", String.class)).isNotBlank();
                  assertThat(binding.acknowledgement().obligation().actorOrigin())
                      .isEqualTo(
                          new net.firedevops.firemud.gamesession.client
                              .CanonicalGameplayRuntimeActorReference.CreationOrigin(origin));
                  var changed =
                      request.toBuilder()
                          .setPlayerCreatedOrigin(
                              origin.toBuilder().setMutationDigest("4".repeat(64)))
                          .build();
                  assertThatThrownBy(() ->
                          binding
                              .owner()
                              .installForTransition(
                                  binding.installation(),
                                  binding.acknowledgement().obligation().transitionId(),
                                  changed))
                      .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
                  var substituted =
                      request.toBuilder()
                          .setAssignmentUuid(origin.getCreationOperationUuid())
                          .setAssignmentIntentDigest(origin.getMutationDigest())
                          .build();
                  assertThatThrownBy(() ->
                          binding
                              .owner()
                              .installForTransition(
                                  binding.installation(),
                                  binding.acknowledgement().obligation().transitionId(),
                                  substituted))
                      .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
                  var unknownOrigin =
                      origin.toBuilder()
                          .setUnknownFields(
                              com.google.protobuf.UnknownFieldSet.newBuilder()
                                  .addField(
                                      99,
                                      com.google.protobuf.UnknownFieldSet.Field.newBuilder()
                                          .addVarint(1L)
                                          .build())
                                  .build())
                          .build();
                  var extended = request.toBuilder().setPlayerCreatedOrigin(unknownOrigin).build();
                  assertThatThrownBy(() ->
                          binding
                              .owner()
                              .installForTransition(
                                  binding.installation(),
                                  binding.acknowledgement().obligation().transitionId(),
                                  extended))
                      .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
                  // Still structurally valid authenticated response, but no longer the original
                  // projection.
                  created.projectionFence.incrementAndGet();
                  assertThatThrownBy(() -> binding.owner().bridge(binding.installation()))
                      .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
                      .hasMessage("A retry changed the retained Entity or World bridge source");
                  created.projectionFence.decrementAndGet();
                  assertThat(binding.owner().bridge(binding.installation()).obligation())
                      .isEqualTo(binding.acknowledgement().obligation());
                });
        assertThat(proof.exactLostReplyRetry()).isTrue();
        assertThat(proof.runtimeEntityId()).isEqualTo(191L);
        assertThat(proof.entityProjectionGeneration()).isEqualTo(21L);
        assertThat(proof.entityProjectionFence()).isEqualTo(22L);
        assertThat(created.reads.get()).isGreaterThanOrEqualTo(13);
      }
    } finally {
      dropSchema(testSchema.schema());
    }
  }

  @Test
  void laterPlacementWithoutPrivateGrantRefusesCompatibilityTakeover() {
    assertThatThrownBy(() -> bridgeLaterPlacement(false, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void laterPlacementReusesCurrentGrantAndPreservesInitialTimelineProvenance(
      boolean expireBeforeBridge) throws Exception {
    var result = bridgeLaterPlacement(expireBeforeBridge, false);
    if (expireBeforeBridge) {
      assertThat(result.expiredGrantRejectedWithoutStateChange()).isTrue();
      assertThat(result.second()).isNull();
      return;
    }
    assertThat(result.firstTimelineProvenancePreserved()).isTrue();
    assertThat(result.initialMetaUnchanged()).isTrue();
    assertThat(result.first().exactLostReplyRetry()).isTrue();
    assertThat(result.second().exactLostReplyRetry()).isTrue();
    assertThat(result.second().executorFence()).isEqualTo(result.first().executorFence());
    assertThat(result.foreignOwnerCapabilityRejectedWithoutStateChange()).isTrue();
    assertThat(result.expiredGrantRejectedWithoutStateChange()).isTrue();
  }

  private CanonicalGameplayRegionOwnerCompositionFixture.TwoBindingProof bridgeLaterPlacement(
      boolean expireBeforeBridge, boolean freshGrant) throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    TestSchema schema = newTestSchema();
    try (var compositionPool = newCompositionPool(schema)) {
      var compositionDsl = DSL.using(compositionPool, SQLDialect.POSTGRES);
      try (RedisFixture redis = RedisFixture.open()) {
        redis.admin().flushdb();
      }
      var target =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
              schema.dataSource(), UUID.randomUUID(), "firemud");
      var first = WorldFixture.open(target);
      var original = first.original.request();
      var secondRequest =
          first.request().toBuilder()
              .setPlacementOperationUuid(UUID.randomUUID().toString())
              .setCharacterUuid(UUID.randomUUID().toString())
              .setAssignmentUuid(UUID.randomUUID().toString())
              .build();
      var secondLifecycle =
          new WorldCanonicalInstanceLifecycleEvidence.Request(
              original.schemaVersion(),
              WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(
                  UUID.fromString(secondRequest.getPlacementOperationUuid())),
              original.targetNamespace(),
              original.canonicalTenantId(),
              original.worldSlug(),
              original.canonicalGameInstanceId(),
              original.playableStateNamespaceId(),
              original.playableStateScope(),
              original.publicProduction(),
              original.controlPlaneRequestId(),
              original.canonicalVersionId(),
              original.expectedDescriptorRequestDigest(),
              original.expectedDescriptorResultDigest(),
              original.expectedReleaseAttestationDigest());
      var secondEvidence = mock(WorldCanonicalInstanceLifecycleEvidence.class);
      when(secondEvidence.request()).thenReturn(secondLifecycle);
      when(secondEvidence.lifecycleStatus())
          .thenAnswer(ignored -> first.original.lifecycleStatus());
      when(secondEvidence.lifecycleEpoch()).thenAnswer(ignored -> first.original.lifecycleEpoch());
      when(secondEvidence.rowVersion()).thenAnswer(ignored -> first.original.rowVersion());
      when(secondEvidence.captureId()).thenAnswer(ignored -> first.original.captureId());
      when(secondEvidence.graphSha256()).thenAnswer(ignored -> first.original.graphSha256());
      when(secondEvidence.preparationInputDigest())
          .thenAnswer(ignored -> first.original.preparationInputDigest());
      when(secondEvidence.operationalRegionAssignments())
          .thenAnswer(ignored -> first.original.operationalRegionAssignments());
      // One retained owner uses one resolver, with both exact World placements routed through it.
      var secondResponse = regionResponse(secondRequest, secondEvidence);
      when(first.initialClient.readInitialPlayerLocationRegion(secondRequest))
          .thenReturn(secondResponse);
      when(first.lifecycleClient.read(secondLifecycle)).thenReturn(secondEvidence);
      assertThat(secondLifecycle.readRequestId()).isNotEqualTo(original.readRequestId());
      try (var entity = EntityReferenceFixture.open(secondRequest.getCharacterUuid())) {
        return CanonicalGameplayRegionOwnerCompositionFixture.installAndBridgeTwoCandidates(
            compositionDsl,
            REDIS.getHost(),
            REDIS.getMappedPort(REDIS_PORT),
            first.request(),
            target.playableTarget(),
            first.resolver(),
            entity.client(),
            new CanonicalGameplayRegionOwnerCompositionFixture.SecondBinding(
                secondRequest,
                target.playableTarget(),
                first.resolver(),
                entity.client(),
                expireBeforeBridge,
                freshGrant));
      }
    } finally {
      dropSchema(schema.schema());
    }
  }

  private static Server entityReferenceServer(String secondCharacterId) throws Exception {
    var service =
        new CanonicalPreseededActorAssignmentServiceGrpc
            .CanonicalPreseededActorAssignmentServiceImplBase() {
          @Override
          public void readPreseededActorRuntimeReference(
              ReadPreseededActorRuntimeReferenceRequest request,
              StreamObserver<ReadPreseededActorRuntimeReferenceResponse> observer) {
            var peer = GrpcPeerIdentity.current();
            if (peer == null || !ENTITY_CLIENT_PEER.equals(peer.uri())) {
              observer.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
              return;
            }
            // Controlled source maps distinct actors to distinct scoped runtime projections.
            observer.onNext(
                entityResponse(request).toBuilder()
                    .setRuntimeEntityId(
                        request.getCharacterUuid().equals(secondCharacterId) ? 92L : 91L)
                    .build());
            observer.onCompleted();
          }
        };
    return entityReferenceServer(service);
  }

  private static Server entityReferenceServer(io.grpc.BindableService service) throws Exception {
    var factory =
        new BoundedGrpcServerFactory(
            "127.0.0.1:0",
            List.of(),
            pki.keyManagerFactory(pki.identity("entity-server")),
            pki.trustManagerFactory(),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES);
    factory.addService(ServerInterceptors.intercept(service, new GrpcPeerIdentityInterceptor()));
    return factory.createServer().start();
  }

  private static ReadPreseededActorRuntimeReferenceResponse entityResponse(
      ReadPreseededActorRuntimeReferenceRequest request) {
    return ReadPreseededActorRuntimeReferenceResponse.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid(request.getAssignmentUuid())
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setCharacterUuid(request.getCharacterUuid())
        .setIntentDigest(request.getIntentDigest())
        .setExpectedTarget(request.getExpectedTarget())
        .setPublishedOwnerProofDigest("f".repeat(64))
        .setRuntimeEntityId(91L)
        .setProjectionGeneration(11L)
        .setProjectionFence(12L)
        .setCorePayload(
            PreseededActorAssignmentCorePayload.newBuilder()
                .setActorKind(CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                .setDisplayName("Fixture Player"))
        .build();
  }

  private static final class ControlledConnectionFailureDataSource extends DelegatingDataSource {
    private volatile boolean connectionsUnavailable;

    private ControlledConnectionFailureDataSource(DataSource target) {
      super(target);
    }

    void failConnections() {
      connectionsUnavailable = true;
    }

    void restoreConnections() {
      connectionsUnavailable = false;
    }

    @Override
    public Connection getConnection() throws SQLException {
      if (connectionsUnavailable) {
        throw new SQLException("Controlled test-owned PostgreSQL connection failure");
      }
      return super.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
      if (connectionsUnavailable) {
        throw new SQLException("Controlled test-owned PostgreSQL connection failure");
      }
      return super.getConnection(username, password);
    }
  }

  @Test
  void recoveryReadTimeoutRetiresTheStalledConnectionAndReturnsTheWorker() throws Exception {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(POSTGRES);
    try (var pool = new HikariDataSource()) {
      pool.setJdbcUrl(POSTGRES.getJdbcUrl());
      pool.setUsername(POSTGRES.getUsername());
      pool.setPassword(POSTGRES.getPassword());
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(0);
      pool.setConnectionTimeout(2000);
      var recovery = new RegionalPlayConfiguration.RecoveryConnections(pool);
      try (var loan = recovery.acquire()) {
        assertThat(loan.getNetworkTimeout()).isEqualTo(5000);
      }
      try (var ordinary = pool.getConnection()) {
        assertThat(ordinary.getNetworkTimeout()).isZero();
      }
      var cleanup =
          RegionalPlayConfiguration.RecoveryConnections.bounded(
              DSL.using(pool, SQLDialect.POSTGRES));
      long started = System.nanoTime();
      assertThatThrownBy(() -> cleanup.transaction(tx -> tx.dsl().execute("select pg_sleep(30)")))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(15));
      assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
      assertThat(cleanup.fetchValue("select 1")).isEqualTo(1);
    }
  }

  private static HikariDataSource newCompositionPool(TestSchema schema) {
    var pool = new HikariDataSource();
    pool.setDataSource(schema.dataSource());
    pool.setMaximumPoolSize(4);
    pool.setMinimumIdle(0);
    return pool;
  }

  private static TestSchema newTestSchema() {
    return newTestSchema(null);
  }

  private static TestSchema newTestSchema(String targetVersion) {
    String schema = "gs_region_member_order_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(POSTGRES.getDriverClassName());
    String separator = POSTGRES.getJdbcUrl().contains("?") ? "&" : "?";
    dataSource.setUrl(POSTGRES.getJdbcUrl() + separator + "currentSchema=" + schema);
    dataSource.setUsername(POSTGRES.getUsername());
    dataSource.setPassword(POSTGRES.getPassword());
    var migrations = regionMigrations(dataSource, schema);
    if (targetVersion != null) migrations.target(targetVersion);
    migrations.load().migrate();
    return new TestSchema(schema, dataSource, DSL.using(dataSource, SQLDialect.POSTGRES));
  }

  private static org.flywaydb.core.api.configuration.FluentConfiguration regionMigrations(
      DataSource dataSource, String schema) {
    return CanonicalGameplayIssuerTestFixtures.migrationConfiguration(
        dataSource,
        schema,
        "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize());
  }

  private static void dropSchema(String schema) {
    try (var connection =
            java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Failed to dispose reverse-order region/member schema", failure);
    }
  }

  /** Controlled current-incarnation fixture; it does not attest production Redis custody. */
  private static CanonicalGameplayRegionIncarnationSource.StableEvidence stableIncarnation(
      CanonicalGameplayRegionIncarnationSource.RegionScope scope, String storageGeneration) {
    return stableIncarnation(
        scope, storageGeneration, "e".repeat(64), "f".repeat(64), "1".repeat(64));
  }

  private static CanonicalGameplayRegionIncarnationSource.StableEvidence stableIncarnation(
      CanonicalGameplayRegionIncarnationSource.RegionScope scope,
      String storageGeneration,
      String profileEvidenceDigest,
      String recoveryEvidenceDigest,
      String unfinishedWorkEvidenceDigest) {
    var deployment =
        new CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence(
            "controlled-deployment",
            "deployment-generation-1",
            List.of("node-a"),
            "redis-build-1",
            "script-registry-v1",
            "sha256:" + "a".repeat(64),
            "READY",
            "boot-1",
            "startup-1",
            storageGeneration,
            "aof-1");
    return CanonicalGameplayRegionIncarnationSource.StableEvidence.fromCurrentSource(
        scope,
        "controlled-region-attestor",
        "b".repeat(64),
        deployment,
        "c".repeat(64),
        "d".repeat(64),
        true,
        "controlled-non-reset-profile-v1",
        profileEvidenceDigest,
        true,
        recoveryEvidenceDigest,
        true,
        unfinishedWorkEvidenceDigest);
  }

  private static final class ControlledStableIncarnationSource
      implements CanonicalGameplayRegionIncarnationSource {
    private CanonicalGameplayRegionIncarnationSource.StableEvidence current;

    @Override
    public synchronized CanonicalGameplayRegionIncarnationSource.StableEvidence readCurrent(
        CanonicalGameplayRegionIncarnationSource.RegionScope scope) {
      if (current == null) current = stableIncarnation(scope, "storage-generation-1");
      if (!current.scope().equals(scope))
        throw new IllegalStateException("Controlled scope changed");
      return current;
    }

    synchronized void changeStorageGeneration(String value) {
      current = stableIncarnation(current.scope(), value);
    }

    synchronized void restoreStorageGeneration() {
      current = stableIncarnation(current.scope(), "storage-generation-1");
    }

    synchronized void changeRecoveryEvidence() {
      current =
          stableIncarnation(
              current.scope(),
              "storage-generation-1",
              "e".repeat(64),
              "0".repeat(64),
              "1".repeat(64));
    }

    synchronized void restoreRecoveryEvidence() {
      current = stableIncarnation(current.scope(), "storage-generation-1");
    }
  }

  private static final class BlockingStableIncarnationSource
      implements CanonicalGameplayRegionIncarnationSource {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch exited = new CountDownLatch(1);
    private Deadline enteredAt;

    @Override
    public CanonicalGameplayRegionIncarnationSource.StableEvidence readCurrent(
        CanonicalGameplayRegionIncarnationSource.RegionScope scope) {
      enteredAt = Deadline.after(0, TimeUnit.NANOSECONDS);
      entered.countDown();
      boolean interrupted = false;
      try {
        while (true) {
          try {
            release.await();
            break;
          } catch (InterruptedException ignored) {
            interrupted = true;
          }
        }
        return stableIncarnation(scope, "storage-generation-1");
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
        exited.countDown();
      }
    }
  }

  private static RuntimeIdentity runtimeIdentity(String instanceId) {
    return new RuntimeIdentity(
        "game-session-service",
        instanceId,
        "localhost",
        NOW,
        "controlled-test",
        "controlled-sha",
        "controlled-image");
  }

  private static CanonicalGameplayRegionLeaseOwner owner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      WorldFixture world,
      String instanceId,
      CanonicalGameplayRegionIncarnationSource incarnationSource) {
    return owner(
        bindingInventory,
        statusRepository,
        redisOwner,
        world,
        instanceId,
        incarnationSource,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static CanonicalGameplayRegionLeaseOwner ownerWithLiveClock(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      WorldFixture world,
      String instanceId,
      CanonicalGameplayRegionIncarnationSource incarnationSource) {
    return owner(
        bindingInventory,
        statusRepository,
        redisOwner,
        world,
        instanceId,
        incarnationSource,
        Clock.systemUTC());
  }

  private static CanonicalGameplayRegionLeaseOwner owner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      WorldFixture world,
      String instanceId,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      Clock ownerClock) {
    return new CanonicalGameplayRegionLeaseOwner(
        bindingInventory,
        statusRepository,
        redisOwner,
        incarnationSource,
        world.resolver(),
        runtimeIdentity(instanceId),
        Duration.ofSeconds(30),
        ownerClock);
  }

  private static void initializeTimelineWithoutCreationPermission(
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      String instanceId) {
    try (CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization session =
        redisOwner.prepareTimelineInitialization(
            preparation, Duration.ofSeconds(30), runtimeIdentity(instanceId))) {
      session.initialize(null);
    }
  }

  private static CanonicalGameplayBindingProvisionalCasEvidence provisionalEvidence(
      CanonicalInitialPlayerLocationRequest request) {
    return provisionalEvidence(
        request,
        UUID.fromString(request.getExpectedTarget().getCanonicalTenantUuid()),
        BigInteger.ONE);
  }

  private static CanonicalGameplayBindingProvisionalCasEvidence provisionalEvidence(
      CanonicalInitialPlayerLocationRequest request, UUID tenantId, BigInteger regionEpoch) {
    return provisionalEvidence(request, tenantId, regionEpoch, TRANSITION_ID);
  }

  private static CanonicalGameplayBindingProvisionalCasEvidence provisionalEvidence(
      CanonicalInitialPlayerLocationRequest request,
      UUID tenantId,
      BigInteger regionEpoch,
      UUID transitionId) {
    var evidence = mock(CanonicalGameplayBindingProvisionalCasEvidence.class);
    var transition = mock(CanonicalGameplayBindingTransitionSnapshot.class);
    var candidate = mock(CanonicalGameplayBindingInventoryEntry.class);
    var identity = mock(CanonicalGameplayBindingIdentity.class);
    var target = request.getExpectedTarget();
    UUID gameInstanceId = UUID.fromString(target.getGameInstanceId());
    UUID sessionId =
        UUID.nameUUIDFromBytes(
            ("region-owner-session-" + transitionId).getBytes(StandardCharsets.UTF_8));
    CanonicalGameplayBindingRef bindingRef =
        CanonicalGameplayBindingRef.of(tenantId, gameInstanceId, sessionId.toString());
    when(evidence.transition()).thenReturn(transition);
    when(evidence.candidate()).thenReturn(candidate);
    when(transition.status())
        .thenReturn(CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL);
    when(transition.transitionId()).thenReturn(transitionId);
    when(candidate.lifecycle())
        .thenReturn(CanonicalGameplayBindingInventoryEntry.Lifecycle.PROVISIONAL);
    when(candidate.bindingRef()).thenReturn(bindingRef);
    when(candidate.bindingGeneration()).thenReturn(BigInteger.ONE);
    when(candidate.transitionId()).thenReturn(transitionId);
    when(candidate.identity()).thenReturn(identity);
    when(identity.accountId()).thenReturn(UUID.fromString(request.getCanonicalAccountUuid()));
    when(identity.characterId()).thenReturn(UUID.fromString(request.getCharacterUuid()));
    when(identity.tenantId()).thenReturn(tenantId);
    when(identity.gameInstanceId()).thenReturn(gameInstanceId);
    when(identity.runtimeGameInstanceId()).thenReturn(23L);
    when(identity.sessionId()).thenReturn(sessionId.toString());
    when(identity.playableStateNamespaceId())
        .thenReturn(UUID.fromString(target.getPlayableStateNamespaceUuid()));
    when(identity.playableStateScope()).thenReturn("SHARED");
    when(identity.regionId()).thenReturn(OPERATIONAL_REGION_ID);
    when(identity.regionEpoch()).thenReturn(regionEpoch);
    return evidence;
  }

  private static CanonicalGameplayRegionRuntimeStatusRepository.Source source(
      WorldCanonicalInstanceLifecycleEvidence evidence) {
    return new CanonicalGameplayRegionRuntimeStatusRepository.Source(
        evidence.request().canonicalTenantId(),
        evidence.request().canonicalGameInstanceId(),
        CANONICAL_REGION_ID,
        OPERATIONAL_REGION_ID,
        evidence.lifecycleEpoch(),
        evidence.rowVersion(),
        evidence.request(),
        evidence.captureId(),
        evidence.graphSha256(),
        evidence.preparationInputDigest());
  }

  private static WorldCanonicalInstanceLifecycleEvidence changedEvidence(
      WorldCanonicalInstanceLifecycleEvidence original) {
    var changed = mock(WorldCanonicalInstanceLifecycleEvidence.class);
    when(changed.request()).thenReturn(original.request());
    when(changed.lifecycleStatus()).thenReturn("ACTIVE");
    when(changed.lifecycleEpoch()).thenReturn(original.lifecycleEpoch());
    when(changed.rowVersion()).thenReturn(original.rowVersion() + 1L);
    when(changed.captureId()).thenReturn(UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"));
    when(changed.graphSha256()).thenReturn(original.graphSha256());
    when(changed.preparationInputDigest()).thenReturn(original.preparationInputDigest());
    when(changed.operationalRegionAssignments())
        .thenReturn(original.operationalRegionAssignments());
    return changed;
  }

  private static CanonicalInitialPlayerLocationRequest initialLocationRequest(
      WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest) {
    var target =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(lifecycleRequest.canonicalTenantId().toString())
            .setRealmUuid("33333333-3333-4333-8333-333333333333")
            .setWorldSlug(lifecycleRequest.worldSlug())
            .setRealmSlug("test-realm")
            .setGameInstanceId(lifecycleRequest.canonicalGameInstanceId().toString())
            .setCatalogRevision(1L)
            .setCanonicalVersionUuid(lifecycleRequest.canonicalVersionId().toString())
            .setFrozenPolicyDigest("a".repeat(64))
            .setPlayableStateNamespaceUuid(lifecycleRequest.playableStateNamespaceId().toString())
            .setPublishedReleaseBundleRef("published/test/v1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .build();
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid("44444444-4444-4444-8444-444444444444")
        .setExpectedTarget(target)
        .setCanonicalAccountUuid(ACCOUNT_ID.toString())
        .setCharacterUuid(CHARACTER_ID.toString())
        .setAssignmentUuid("77777777-7777-4777-8777-777777777777")
        .setAssignmentIntentDigest("b".repeat(64))
        .setInitialAdmissionHoldUuid("88888888-8888-4888-8888-888888888888")
        .setInitialAdmissionHoldFence("99999999-9999-4999-8999-999999999999")
        .setInitialAdmissionRequestId("initial-attempt-1")
        .setInitialAdmissionRequestDigest("c".repeat(64))
        .setActiveLifecycleEpoch(7L)
        .setTerminalProofDigest("sha256:" + "d".repeat(64))
        .setCommittedPointerVersion(1L)
        .setAuditEventId(1L)
        .build();
  }

  private static CanonicalInitialPlayerLocationRequest initialLocationRequest(
      CanonicalGameplayBindingRuntimeTestFixtures.RuntimeTarget target) {
    var expectedTarget =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(target.canonicalTenantId().toString())
            .setRealmUuid(target.realmId().toString())
            .setWorldSlug(target.worldSlug())
            .setRealmSlug(target.realmSlug())
            .setGameInstanceId(target.gameInstanceUuid().toString())
            .setCatalogRevision(target.catalogRevision())
            .setCanonicalVersionUuid(target.canonicalVersionId().toString())
            .setFrozenPolicyDigest("a".repeat(64))
            .setPlayableStateNamespaceUuid(target.playableStateNamespaceId().toString())
            .setPublishedReleaseBundleRef(target.publishedReleaseBundleRef())
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .build();
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(UUID.randomUUID().toString())
        .setExpectedTarget(expectedTarget)
        .setCanonicalAccountUuid(ACCOUNT_ID.toString())
        .setCharacterUuid(CHARACTER_ID.toString())
        .setAssignmentUuid(UUID.randomUUID().toString())
        .setAssignmentIntentDigest("b".repeat(64))
        .setInitialAdmissionHoldUuid(target.holdId().toString())
        .setInitialAdmissionHoldFence(target.holdFence().toString())
        .setInitialAdmissionRequestId(target.initialAdmissionRequestId())
        .setInitialAdmissionRequestDigest(target.initialAdmissionRequestDigest())
        .setActiveLifecycleEpoch(target.activeWorldEpoch())
        .setTerminalProofDigest(target.ownerProofDigest())
        .setCommittedPointerVersion(target.pointerVersion())
        .setAuditEventId(target.auditEventId())
        .build();
  }

  private static CanonicalInitialPlayerLocationRegionResponse regionResponse(
      CanonicalInitialPlayerLocationRequest request,
      WorldCanonicalInstanceLifecycleEvidence evidence) {
    var placement =
        CanonicalInitialPlayerLocationResponse.newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(request.getPlacementOperationUuid())
            .setRequestDigest("sha256:" + "e".repeat(64))
            .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
            .setCharacterUuid(request.getCharacterUuid())
            .setAssignmentUuid(request.getAssignmentUuid())
            .setAssignmentIntentDigest(request.getAssignmentIntentDigest())
            .setResultDigest("sha256:" + "f".repeat(64))
            .setOutcome(
                CanonicalInitialPlayerLocationOutcome
                    .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED)
            .setStartLocation(
                net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRoom
                    .newBuilder()
                    .setCanonicalTenantUuid(request.getExpectedTarget().getCanonicalTenantUuid())
                    .setCanonicalVersionUuid(request.getExpectedTarget().getCanonicalVersionUuid())
                    .setRoomTemplateUuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"))
            .setPrivateRuntimeRoomKey("91")
            .build();
    if (request.hasPlayerCreatedOrigin()) {
      placement =
          placement.toBuilder()
              .setSchemaVersion(2)
              .setPlayerCreatedOrigin(request.getPlayerCreatedOrigin())
              .build();
    }
    var lifecycle =
        net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationLifecycleConsequence
            .newBuilder()
            .setCanonicalRequestBytes(
                com.google.protobuf.ByteString.copyFrom(evidence.request().canonicalBytes()))
            .setLifecycleStatus(evidence.lifecycleStatus())
            .setLifecycleEpoch(evidence.lifecycleEpoch())
            .setRowVersion(evidence.rowVersion())
            .setCaptureUuid(evidence.captureId().toString())
            .setGraphSha256(evidence.graphSha256())
            .setPreparationInputDigest(evidence.preparationInputDigest())
            .build();
    return CanonicalInitialPlayerLocationRegionResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementResult(placement)
        .setExpectedTarget(request.getExpectedTarget())
        .setCanonicalRegionInstanceUuid(CANONICAL_REGION_ID.toString())
        .setOperationalRegionUuid(OPERATIONAL_REGION_ID.toString())
        .setPrivateWorldInstanceKey(7L)
        .setObservedRuntimeRoomKey(91L)
        .setLifecycle(lifecycle)
        .build();
  }

  private static long fenceSequenceValue(DSLContext dsl) {
    Record row = dsl.fetchOne("SELECT last_value FROM game_session_region_executor_fence_seq");
    if (row == null) throw new AssertionError("Region fence sequence row was missing");
    Long value = row.get("last_value", Long.class);
    if (value == null || value <= 0L) throw new AssertionError("Region fence sequence was invalid");
    return value;
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static void assertHeldWithoutRedisWrites(
      DSLContext dsl,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      RedisFixture redis,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation) {
    assertThat(statusRepository.find(source)).isEmpty();
    var row =
        dsl.fetchSingle(
            "SELECT phase, initialization_claim_generation"
                + " FROM game_session_region_timeline_preparation"
                + " WHERE initialization_operation_id = ?",
            preparation.operationId());
    assertThat(row.get("phase", String.class)).isEqualTo("INITIALIZING");
    assertThat(row.get("initialization_claim_generation", UUID.class)).isNotNull();
    for (String key :
        List.of(
            CanonicalGameplayRegionRedisKeys.lease(
                source.tenantId(), source.gameInstanceId(), source.regionId()),
            CanonicalGameplayRegionRedisKeys.meta(
                source.tenantId(), source.gameInstanceId(), source.regionId()))) {
      assertThat(redis.admin().type(ascii(key))).isEqualTo("none");
    }
  }

  private static void assertPreparedTimelineUnchanged(
      DSLContext dsl,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      RedisFixture redis,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation) {
    var observed = statusRepository.findTimelinePreparation(source).orElseThrow();
    assertThat(observed.operationId()).isEqualTo(preparation.operationId());
    assertThat(observed.sourceDigest()).isEqualTo(preparation.sourceDigest());
    assertThat(observed.phase())
        .isEqualTo(
            CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.PREPARED);
    var row =
        dsl.fetchSingle(
            "SELECT phase, initialization_claim_generation"
                + " FROM game_session_region_timeline_preparation"
                + " WHERE initialization_operation_id = ?",
            preparation.operationId());
    assertThat(row.get("phase", String.class)).isEqualTo("PREPARED");
    assertThat(row.get("initialization_claim_generation", UUID.class)).isNull();
    assertThat(
            redis
                .admin()
                .type(
                    ascii(
                        CanonicalGameplayRegionRedisKeys.lease(
                            source.tenantId(), source.gameInstanceId(), source.regionId()))))
        .isEqualTo("none");
    assertThat(
            redis
                .admin()
                .type(
                    ascii(
                        CanonicalGameplayRegionRedisKeys.meta(
                            source.tenantId(), source.gameInstanceId(), source.regionId()))))
        .isEqualTo("none");
  }

  private static final class WorldFixture {
    private final WorldCanonicalInstanceLifecycleEvidence original;
    private final CanonicalInitialPlayerLocationRequest request;
    private final CanonicalInitialPlayerLocationClient initialClient;
    private final WorldCanonicalInstanceLifecycleClient lifecycleClient;
    private final AtomicReference<WorldCanonicalInstanceLifecycleEvidence> current;
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicBoolean replacementReplySupplied = new AtomicBoolean();
    private volatile int replaceOnRead = -1;
    private volatile WorldCanonicalInstanceLifecycleEvidence replacement;
    private volatile int callbackOnRead = -1;
    private volatile Runnable afterRead = () -> {};
    private final java.util.List<io.grpc.Deadline> observedDeadlines = new java.util.ArrayList<>();
    private final CanonicalInitialPlayerLocationRegionResolver resolver;

    private WorldFixture(WorldCanonicalInstanceLifecycleEvidence original) {
      this(original, initialLocationRequest(original.request()));
    }

    private WorldFixture(
        WorldCanonicalInstanceLifecycleEvidence original,
        CanonicalInitialPlayerLocationRequest request) {
      this.original = original;
      this.current = new AtomicReference<>(original);
      this.request = request;
      this.initialClient = mock(CanonicalInitialPlayerLocationClient.class);
      this.lifecycleClient = mock(WorldCanonicalInstanceLifecycleClient.class);
      when(initialClient.readInitialPlayerLocationRegion(request))
          .thenAnswer(invocation -> {
            int read = reads.incrementAndGet();
            if (read == replaceOnRead) current.set(replacement);
            CanonicalInitialPlayerLocationRegionResponse response =
                regionResponse(request, current.get());
            if (read == replaceOnRead) replacementReplySupplied.set(true);
            if (read == callbackOnRead) afterRead.run();
            return response;
          });
      when(initialClient.readInitialPlayerLocationRegion(
              org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            io.grpc.Deadline deadline = invocation.getArgument(1);
            assertThat(deadline).isNotNull();
            observedDeadlines.add(deadline);
            return initialClient.readInitialPlayerLocationRegion(invocation.getArgument(0));
          });
      when(lifecycleClient.read(original.request())).thenAnswer(invocation -> current.get());
      when(lifecycleClient.read(
              org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            io.grpc.Deadline deadline = invocation.getArgument(1);
            assertThat(deadline).isNotNull();
            observedDeadlines.add(deadline);
            return lifecycleClient.read(invocation.getArgument(0));
          });
      this.resolver =
          new CanonicalInitialPlayerLocationRegionResolver(
              initialClient, new CanonicalRegionBootstrapAssignmentResolver(lifecycleClient));
    }

    static WorldFixture open() throws Exception {
      return new WorldFixture(AuthoringFixtures.lifecycleEvidence("ACTIVE", 7L));
    }

    static WorldFixture open(CanonicalGameplayBindingRuntimeTestFixtures.RuntimeTarget target) {
      var lifecycleRequest =
          new WorldCanonicalInstanceLifecycleEvidence.Request(
              WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
              UUID.randomUUID(),
              target.targetNamespace(),
              target.canonicalTenantId(),
              target.worldSlug(),
              target.gameInstanceUuid(),
              target.playableStateNamespaceId(),
              target.playableStateScope(),
              true,
              target.controlPlaneRequestId(),
              target.canonicalVersionId(),
              "sha256:" + "a".repeat(64),
              "sha256:" + "b".repeat(64),
              "sha256:" + "c".repeat(64));
      var evidence = mock(WorldCanonicalInstanceLifecycleEvidence.class);
      when(evidence.request()).thenReturn(lifecycleRequest);
      when(evidence.lifecycleStatus()).thenReturn("ACTIVE");
      when(evidence.lifecycleEpoch()).thenReturn(target.activeWorldEpoch());
      when(evidence.rowVersion()).thenReturn(1L);
      when(evidence.captureId()).thenReturn(UUID.randomUUID());
      when(evidence.graphSha256()).thenReturn("d".repeat(64));
      when(evidence.preparationInputDigest()).thenReturn("sha256:" + "e".repeat(64));
      when(evidence.operationalRegionAssignments())
          .thenReturn(java.util.Map.of(CANONICAL_REGION_ID, OPERATIONAL_REGION_ID));
      return new WorldFixture(evidence, initialLocationRequest(target));
    }

    CanonicalInitialPlayerLocationRegionResolver resolver() {
      return resolver;
    }

    CanonicalInitialPlayerLocationRequest request() {
      return request;
    }

    WorldCanonicalInstanceLifecycleEvidence originalEvidence() {
      return original;
    }

    void replaceOnRead(int read, WorldCanonicalInstanceLifecycleEvidence evidence) {
      resetReads();
      this.replaceOnRead = read;
      this.replacement = evidence;
    }

    void setAfterRead(int read, Runnable action) {
      resetReads();
      this.callbackOnRead = read;
      this.afterRead = action;
    }

    void resetReads() {
      reads.set(0);
      replacementReplySupplied.set(false);
      current.set(original);
      replaceOnRead = -1;
      replacement = null;
      callbackOnRead = -1;
      afterRead = () -> {};
    }
  }

  private static final class EntityReferenceFixture implements AutoCloseable {
    private final Server server;
    private final CanonicalPreseededActorRuntimeReferenceClient client;

    private EntityReferenceFixture(
        Server server, CanonicalPreseededActorRuntimeReferenceClient client) {
      this.server = server;
      this.client = client;
    }

    static EntityReferenceFixture open() throws Exception {
      return open(null);
    }

    static EntityReferenceFixture open(String secondCharacterId) throws Exception {
      Server server = entityReferenceServer(secondCharacterId);
      ServiceEndpointsProperties endpoints = new ServiceEndpointsProperties();
      endpoints.setEntityManagementService("localhost:" + server.getPort());
      var client =
          new CanonicalPreseededActorRuntimeReferenceClient(
              endpoints,
              pki.clientProperties(pkiDirectory, pki.identity("client")),
              new GrpcChannelFactory(),
              "firemud");
      try {
        client.init();
        return new EntityReferenceFixture(server, client);
      } catch (Exception failure) {
        client.close();
        server.shutdownNow();
        throw failure;
      }
    }

    CanonicalPreseededActorRuntimeReferenceClient client() {
      return client;
    }

    @Override
    public void close() throws Exception {
      client.close();
      server.shutdownNow();
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Controlled Entity reference server did not terminate");
      }
    }
  }

  /** Generated Entity response over real role-bound test mTLS; not an Entity producer proof. */
  private static final class CreatedEntityReferenceFixture implements AutoCloseable {
    private final Server server;
    private final CanonicalPlayerCreatedRuntimeReferenceClient client;
    private final AtomicInteger projectionFence;
    private final AtomicInteger reads;

    private CreatedEntityReferenceFixture(
        Server server,
        CanonicalPlayerCreatedRuntimeReferenceClient client,
        AtomicInteger projectionFence,
        AtomicInteger reads) {
      this.server = server;
      this.client = client;
      this.projectionFence = projectionFence;
      this.reads = reads;
    }

    static CreatedEntityReferenceFixture open(CanonicalInitialPlayerLocationRequest worldRequest)
        throws Exception {
      var target = worldRequest.getExpectedTarget();
      var expected =
          PlayerCreatedActorRuntimeReferenceRequest.newBuilder()
              .setSchemaVersion(1)
              .setOrigin(worldRequest.getPlayerCreatedOrigin())
              .setTenantUuid(target.getCanonicalTenantUuid())
              .setAccountUuid(worldRequest.getCanonicalAccountUuid())
              .setPlayableStateNamespaceUuid(target.getPlayableStateNamespaceUuid())
              .setGameInstanceUuid(target.getGameInstanceId())
              .setCharacterUuid(worldRequest.getCharacterUuid())
              .setCanonicalVersionUuid(target.getCanonicalVersionUuid())
              .setRealmUuid(target.getRealmUuid())
              .setWorldSlug(target.getWorldSlug())
              .setRealmSlug(target.getRealmSlug())
              .build();
      var projectionFence = new AtomicInteger(22);
      var reads = new AtomicInteger();
      var service =
          new CanonicalPlayerCreatedRuntimeReferenceServiceGrpc
              .CanonicalPlayerCreatedRuntimeReferenceServiceImplBase() {
            @Override
            public void readPlayerCreatedActorRuntimeReference(
                PlayerCreatedActorRuntimeReferenceRequest request,
                StreamObserver<PlayerCreatedActorRuntimeReferenceResponse> observer) {
              var peer = GrpcPeerIdentity.current();
              if (peer == null
                  || !ENTITY_CLIENT_PEER.equals(peer.uri())
                  || !expected.equals(request)) {
                observer.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
                return;
              }
              reads.incrementAndGet();
              observer.onNext(
                  PlayerCreatedActorRuntimeReferenceResponse.newBuilder()
                      .setSchemaVersion(1)
                      .setSelector(expected)
                      .setRuntimeEntityId(191L)
                      .setProjectionGeneration(21L)
                      .setProjectionFence(projectionFence.get())
                      .setOriginalCatalogRevision(1L)
                      .setOriginalPointerVersion(1L)
                      .setOriginalActiveLifecycleEpoch(1L)
                      .setOriginalDescriptorDigest("sha256:" + "5".repeat(64))
                      .setOriginalAuthoredBindingDigest("sha256:" + "6".repeat(64))
                      .setOriginalPolicyContentDigest("sha256:" + "7".repeat(64))
                      .build());
              observer.onCompleted();
            }
          };
      Server server = entityReferenceServer(service);
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setEntityManagementService("localhost:" + server.getPort());
      var client =
          new CanonicalPlayerCreatedRuntimeReferenceClient(
              endpoints,
              pki.clientProperties(pkiDirectory, pki.identity("client")),
              new GrpcChannelFactory(),
              "firemud");
      try {
        client.init();
        return new CreatedEntityReferenceFixture(server, client, projectionFence, reads);
      } catch (Exception failure) {
        client.close();
        server.shutdownNow();
        throw failure;
      }
    }

    @Override
    public void close() throws Exception {
      client.close();
      server.shutdownNow();
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException(
            "Controlled created Entity reference server did not terminate");
      }
    }
  }

  private static final class RedisFixture implements AutoCloseable {
    private final RedisClient administrator;
    private final RedisClient ownerClient;
    private final StatefulRedisConnection<byte[], byte[]> adminConnection;
    private final RedisCommands<byte[], byte[]> admin;
    private final RedisScriptCatalog catalog;
    private final List<RedisClient> additionalClients = new ArrayList<>();

    private RedisFixture(
        RedisClient administrator,
        RedisClient ownerClient,
        StatefulRedisConnection<byte[], byte[]> adminConnection,
        RedisCommands<byte[], byte[]> admin,
        RedisScriptCatalog catalog) {
      this.administrator = administrator;
      this.ownerClient = ownerClient;
      this.adminConnection = adminConnection;
      this.admin = admin;
      this.catalog = catalog;
    }

    static RedisFixture open() {
      RedisClient administrator = createClient(null, null);
      StatefulRedisConnection<byte[], byte[]> adminConnection =
          administrator.connect(ByteArrayCodec.INSTANCE);
      RedisCommands<byte[], byte[]> admin = adminConnection.sync();
      admin.flushdb();
      admin.aclSetuser(PRINCIPAL, ownerArguments(PASSWORD, true));
      RedisClient ownerClient = createClient(PRINCIPAL, PASSWORD);
      RedisScriptCatalog catalog =
          RedisScriptCatalog.fromContributions(
              List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
      return new RedisFixture(administrator, ownerClient, adminConnection, admin, catalog);
    }

    private static RedisClient createClient(String username, String password) {
      RedisClient client = PinnedRedisClient.create(clientUri(username, password));
      client.setOptions(ClientOptions.builder().autoReconnect(false).build());
      return client;
    }

    private static RedisURI clientUri(String username, String password) {
      RedisURI.Builder builder =
          RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(REDIS_PORT))
              .withTimeout(Duration.ofSeconds(3));
      if (username != null) builder.withAuthentication(username, password);
      return builder.build();
    }

    CanonicalGameplayRegionLeaseRedisOwner owner() {
      return new CanonicalGameplayRegionLeaseRedisOwner(
          ownerClient, clientUri(PRINCIPAL, PASSWORD), catalog);
    }

    RedisClient ownerClient() {
      return ownerClient;
    }

    RedisCommands<byte[], byte[]> admin() {
      return admin;
    }

    RedisScriptCatalog catalog() {
      return catalog;
    }

    RedisClient additionalClient(String username, String password, boolean allowScriptLoad) {
      admin.aclSetuser(username, ownerArguments(password, allowScriptLoad));
      RedisClient client = createClient(username, password);
      additionalClients.add(client);
      return client;
    }

    void setOwnerScriptLoadAllowed(boolean allowed) {
      admin.aclSetuser(PRINCIPAL, ownerArguments(PASSWORD, allowed));
    }

    void setOwnerTimeAllowed(boolean allowed) {
      admin.aclSetuser(
          PRINCIPAL,
          CanonicalGameplayRegionOwnerCompositionFixture.regionOwnerPermissions(
              PASSWORD, true, allowed));
    }

    void setOwnerCommandAllowed(CommandType command, boolean allowed) {
      var args = new AclSetuserArgs();
      if (allowed) args.addCommand(command);
      else args.removeCommand(command);
      admin.aclSetuser(PRINCIPAL, args);
    }

    private static AclSetuserArgs ownerArguments(String password, boolean allowScriptLoad) {
      return CanonicalGameplayRegionOwnerCompositionFixture.regionOwnerPermissions(
          password, allowScriptLoad, true);
    }

    @Override
    public void close() {
      adminConnection.close();
      additionalClients.forEach(client -> client.shutdown(Duration.ZERO, Duration.ofSeconds(2)));
      ownerClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      administrator.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    }
  }

  private static void retireControlledPostgresConnection(Connection connection)
      throws java.sql.SQLException {
    if (connection == null)
      throw new java.sql.SQLException("Controlled connection is no longer owned");
    var driver = connection.unwrap(org.postgresql.jdbc.PgConnection.class);
    driver.abort(Runnable::run);
    if (!driver.isClosed()) {
      throw new java.sql.SQLException("Controlled PostgreSQL connection did not close");
    }
  }

  private record TestSchema(String schema, DriverManagerDataSource dataSource, DSLContext dsl) {}
}
