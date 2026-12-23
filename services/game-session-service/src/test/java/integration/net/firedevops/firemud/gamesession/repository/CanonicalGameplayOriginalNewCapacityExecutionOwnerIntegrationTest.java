package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.CommandType;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendClaimNotInvoked;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayCapacityOriginCustodyRedisScriptContribution;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.SQLDialect;
import org.jooq.TransactionContext;
import org.jooq.TransactionListener;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultExecuteListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.jdbc.PgConnection;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Native component composition: actual GS SQL/candidate/account-member/issuer/region/final owners.
 * Account lease, signer/JWKS, physical Account OPEN, World/Entity RPC response DTOs, incarnation,
 * launch and empty legacy cohort are controlled fixtures. Real mTLS clients mint private Entity
 * references; real region owners mint grants and ACKs. This does not exercise Account callbacks,
 * INITIAL protected observation, the full coordinator, external source custody or activation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @Test
  void committedCapacityWithoutExecutionCustodyRemainsIndeterminate() throws Exception {
    repairAccountMember();
    bridge(false);
    authorizeKnownAccountSend(inventory.readOriginalNewFinalAdmissionSource(decision));
    var before = physicalImage();
    assertThat(
            fixture
                .dsl()
                .fetchCount(
                    org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
        .isZero();
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage("Original NEW capacity execution is indeterminate");
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage("Original NEW capacity execution is indeterminate");
    assertThat(
            fixture
                .dsl()
                .fetchCount(
                    org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
        .isZero();
    assertThat(physicalImage()).isEqualTo(before);
  }

  @Test
  void deadlineRetiresPostgresDriverAndHikariReplacesBorrowedPoolEntry() throws Exception {
    HikariDataSource pool = new HikariDataSource();
    pool.setPoolName("capacity-retirement-" + UUID.randomUUID());
    pool.setDriverClassName("org.postgresql.Driver");
    pool.setJdbcUrl(databaseSettings().url());
    pool.setUsername(databaseSettings().username());
    pool.setPassword(databaseSettings().password());
    pool.setMaximumPoolSize(1);
    pool.setMinimumIdle(1);
    pool.setAutoCommit(true);
    try {
      DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES);
      assertThat(dsl.configuration().connectionProvider())
          .isInstanceOf(DataSourceConnectionProvider.class);
      var configuredDataSource =
          ((DataSourceConnectionProvider) dsl.configuration().connectionProvider()).dataSource();
      assertThat(configuredDataSource).isInstanceOf(TransactionAwareDataSourceProxy.class);
      assertThat(((TransactionAwareDataSourceProxy) configuredDataSource).getTargetDataSource())
          .isSameAs(pool);
      PgConnection initiallyIdleDriver;
      try (Connection connection = pool.getConnection()) {
        initiallyIdleDriver = connection.unwrap(PgConnection.class);
      }
      org.awaitility.Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .untilAsserted(
              () -> assertThat(pool.getHikariPoolMXBean().getIdleConnections()).isEqualTo(1));

      var capturedBudget =
          new AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget>();
      var executingDriver = new AtomicReference<PgConnection>();
      var backendPid = new java.util.concurrent.atomic.AtomicInteger();
      // Cancel the caller only after the real query is observed active, so observer timing on a
      // slow runner cannot decide the result. Deadline expiry is covered by the budget unit tests.
      Context.CancellableContext deadline = Context.current().withCancellation();
      long callerStartedNanos = System.nanoTime();
      try (var execution = Executors.newVirtualThreadPerTaskExecutor()) {
        var caller =
            execution.submit(() -> {
              var previous = deadline.attach();
              try {
                assertThatThrownBy(() ->
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                            CLOCK,
                            Long.MAX_VALUE,
                            budget -> {
                              capturedBudget.set(budget);
                              return budget
                                  .sql(dsl)
                                  .connectionResult(connection -> {
                                    executingDriver.set(connection.unwrap(PgConnection.class));
                                    try (Statement pidStatement = connection.createStatement();
                                        var rows =
                                            pidStatement.executeQuery("SELECT pg_backend_pid()")) {
                                      assertThat(rows.next()).isTrue();
                                      backendPid.set(rows.getInt(1));
                                    }
                                    try (Statement statement = connection.createStatement()) {
                                      statement.execute("SELECT pg_sleep(30)");
                                      return true;
                                    }
                                  });
                            }))
                    .isInstanceOf(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable
                            .class);
              } finally {
                deadline.detach(previous);
              }
            });
        try {
          // Observe within the budget's own five-second ceiling, then cancel.
          org.awaitility.Awaitility.await()
              .atMost(4, TimeUnit.SECONDS)
              .untilAsserted(() -> {
                int pid = backendPid.get();
                assertThat(pid).isPositive();
                try (Connection observer =
                        java.sql.DriverManager.getConnection(
                            databaseSettings().url(),
                            databaseSettings().username(),
                            databaseSettings().password());
                    var statement =
                        observer.prepareStatement(
                            "SELECT state, query FROM pg_stat_activity WHERE pid = ?")) {
                  statement.setInt(1, pid);
                  try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("state")).isEqualTo("active");
                    assertThat(rows.getString("query")).contains("pg_sleep(30)");
                  }
                }
              });
          assertThat(caller.isDone()).as("the active SQL call is still pending").isFalse();
          deadline.cancel(new IllegalStateException("controlled caller cancellation"));
          long cancelledAfterMillis =
              TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callerStartedNanos);
          caller.get(7, TimeUnit.SECONDS);
          // If the five-second budget could already have expired, the timeout (not the caller
          // cancellation) may have retired the driver; such a run is inconclusive.
          org.junit.jupiter.api.Assumptions.assumeTrue(
              cancelledAfterMillis < 4_500L, "budget timeout may have preceded cancellation");
        } finally {
          execution.shutdownNow();
        }
      }

      PgConnection retiredDriver = executingDriver.get();
      assertThat(retiredDriver).isNotNull().isSameAs(initiallyIdleDriver);
      physicalRelease(capturedBudget.get()).get(5, TimeUnit.SECONDS);
      assertThat(retiredDriver.isClosed()).isTrue();
      org.awaitility.Awaitility.await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(pool.getHikariPoolMXBean().getIdleConnections()).isEqualTo(1);
          });

      try (Connection replacement = pool.getConnection()) {
        PgConnection replacementDriver = replacement.unwrap(PgConnection.class);
        assertThat(replacementDriver).isNotSameAs(retiredDriver);
        assertThat(replacementDriver.isClosed()).isFalse();
        try (Statement statement = replacement.createStatement();
            var rows = statement.executeQuery("SELECT 1")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(1);
        }
      }
    } finally {
      pool.close();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void abortedOriginalRetainsPhysicalClosureAcrossAbortOrdering(boolean closeBeforeAbort)
      throws Exception {
    repairAccountMember();
    bridge();
    if (closeBeforeAbort)
      capacityOwner()
          .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
    if (!closeBeforeAbort)
      capacityOwner()
          .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    var proof =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(proof.disposition()).isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
    var terminal =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT status, terminal_readback FROM game_session_original_new_capacity_execution");
    assertThat(terminal.get("status", String.class)).isEqualTo("CLOSED");
    byte[] terminalReadback = terminal.get("terminal_readback", byte[].class);
    assertThat(terminalReadback).containsExactly(proof.canonicalReadback());
    assertThat(terminalReadback.length).isBetween(1, 512);
    byte[] tombstone =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
            admin,
            ascii(
                capacityKey(tags.assignmentForRetainedCapacityExecution(fixture.transitionId()))));
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(proof.canonicalReadback());
    assertThat(
            CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
                admin,
                ascii(
                    capacityKey(
                        tags.assignmentForRetainedCapacityExecution(fixture.transitionId())))))
        .containsExactly(tombstone);
  }

  @Test
  void nullCapacityExecutionRefusesTheCanonicalFinalPathWithoutMutation() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    String rows = sqlImage();
    var physical = physicalImage();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template()) {
      assertThatThrownBy(() ->
              new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      ownerClient, catalog, CLOCK, tags)
                  .finalizeOriginalNewOnce(source, template, account, issuer, null, deadline()))
          .isExactlyInstanceOf(NullPointerException.class)
          .hasMessage("Exact Account capacity execution is required");
    }
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void missingCapacityExecutionRefusesTheCanonicalFinalPathWithoutMutation() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    byte[] key = ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId())));
    assertThat(admin.type(key)).isEqualTo("none");
    String rows = sqlImage();
    var physical = physicalImage();
    var finalResult = new AtomicReference<Object>();
    var finalCalls = new java.util.concurrent.atomic.AtomicInteger();
    var finalObserver =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            if (event.getCommand().getType() == CommandType.EVALSHA) finalCalls.incrementAndGet();
          }

          @Override
          public void commandSucceeded(CommandSucceededEvent event) {
            if (event.getCommand().getType() == CommandType.EVALSHA) {
              finalResult.set(event.getCommand().getOutput().get());
            }
          }
        };
    ownerClient.addListener(finalObserver);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var bound = raw.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      ownerClient, catalog, CLOCK, tags)
                  .finalizeOriginalNewOnce(
                      source, bound, account, issuer, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Original NEW final admission Redis readback is unavailable");
      // Lettuce wakes the caller just before it reports the command to listeners.
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> assertThat(finalResult).as("FINAL missing-state Redis result").hasValue(-1L));
    } finally {
      ownerClient.removeListener(finalObserver);
    }
    assertThat(finalCalls).as("FINAL Redis EVALSHA dispatch").hasValue(1);
    assertThat(admin.type(key)).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void executionAndTerminalReadbackShareOnePrechargedRecord() throws Exception {
    repairAccountMember();
    bridge(false, 1, 1048576);
    // Execution custody requires the exact send claim before the record-size checks.
    authorizeKnownAccountSend(inventory.readOriginalNewFinalAdmissionSource(decision));
    DSLContext sql = fixture.dsl();
    UUID attempt = controlledCapacity.request().admissionAttemptId();
    byte[] canonical = controlledCapacity.canonicalBytes();
    // Pad with JSON whitespace in the SQL boundary fixture. The actual codec output is smaller.
    String insert =
        """
        WITH payload AS (
            SELECT ?::bytea || convert_to(repeat(' ', ?), 'UTF8') AS bytes
        )
        INSERT INTO game_session_original_new_capacity_execution (
            tenant_id, request_id, admission_id, admission_attempt_id, transition_id,
            capacity_rearm_fence, reservation_id, reservation_fence, mutation_digest,
            execution_digest, canonical_execution, selected_owner_id, selected_owner_fence,
            tenant_gameplay_tag, status)
        SELECT c.tenant_id, c.request_id, c.admission_id, c.admission_attempt_id, c.admission_id,
            c.capacity_rearm_fence, ?, ?, c.mutation_digest,
            'sha256:' || encode(sha256(p.bytes), 'hex'), p.bytes, c.selected_owner_id,
            c.selected_owner_fence, t.tenant_gameplay_tag, 'INSTALL_DISPATCHED'
        FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_tenant_gameplay_tag t USING (tenant_id)
        CROSS JOIN payload p
        WHERE c.admission_attempt_id = ?
        """;
    assertThatThrownBy(() ->
            sql.execute(
                insert,
                canonical,
                1048065 - canonical.length,
                controlledCapacity.reservation().reservationId(),
                controlledCapacity.reservation().reservationFence(),
                attempt))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> {
              assertThat(failure.sqlState()).isEqualTo("23514");
              assertThat(failure).hasMessageContaining("gs_capacity_execution_record_bytes");
            });
    assertThat(
            sql.execute(
                insert,
                canonical,
                1048064 - canonical.length,
                controlledCapacity.reservation().reservationId(),
                controlledCapacity.reservation().reservationFence(),
                attempt))
        .isEqualTo(1);

    String close =
        "UPDATE game_session_original_new_capacity_execution"
            + " SET status = 'CLOSED', terminal_readback = ? WHERE admission_attempt_id = ?";
    assertThatThrownBy(() -> sql.execute(close, new byte[513], attempt))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> {
              assertThat(failure.sqlState()).isEqualTo("23514");
              assertThat(failure).hasMessageContaining("gs_capacity_terminal_record_bytes");
            });
    assertThat(sql.execute(close, new byte[512], attempt)).isEqualTo(1);
    assertThat(
            sql.fetchSingle(
                    "SELECT octet_length(canonical_execution) + octet_length(terminal_readback)"
                        + " FROM game_session_original_new_capacity_execution"
                        + " WHERE admission_attempt_id = ?",
                    attempt)
                .get(0, Integer.class))
        .isEqualTo(1048576);
  }

  @Test
  void exactRequestGuardPreservesTheOnlyActiveCapacitySlot() throws Exception {
    repairAccountMember();
    bridge(false, 1, 134217728L, 2);
    var dsl = fixture.dsl();
    var attempt = controlledCapacity.request().admissionAttemptId();
    var tenant = controlledCapacity.request().identity().tenantId();
    var budget =
        dsl.fetchSingle(
            "SELECT maximum_records, maximum_retained_records"
                + " FROM game_session_capacity_evidence_budget WHERE tenant_id = ?",
            tenant);
    assertThat(budget.get(0, Integer.class)).isEqualTo(1);
    assertThat(budget.get(1, Integer.class)).isEqualTo(2);
    var originalEvidence = controlledCapacity.request().evidence();
    var nextRequest = freshChargeRequest(controlledCapacity.request());
    assertThat(controlledCapacity.request().evidence()).isSameAs(originalEvidence);
    assertThat(nextRequest.evidence()).isNotSameAs(originalEvidence);
    nextRequest.requireCommittable();
    // An independently evidenced attempt with the same capacity mutation reaches the limit.
    assertThatThrownBy(() -> insertChargeForRequest(nextRequest, attempt))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> {
              assertThat(failure.sqlState()).isEqualTo("23514");
              assertThat(failure).hasMessageContaining("Capacity evidence budget is exhausted");
            });
    assertThat(
            dsl.execute(
                "UPDATE game_session_capacity_evidence_charge SET"
                    + " account_send_state='RELEASED_UNSENT' WHERE admission_attempt_id=? AND"
                    + " account_send_state='UNCLAIMED'",
                attempt))
        .isEqualTo(1);
    String retainedChargeSql =
        "SELECT * FROM game_session_capacity_evidence_charge WHERE tenant_id = ?";
    var released = dsl.fetchSingle(retainedChargeSql, tenant);
    assertThat(released.get("admission_attempt_id", UUID.class)).isEqualTo(attempt);
    assertThat(released.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
    // Refuse a mismatched request even though the release has made the slot available.
    assertThatThrownBy(() -> insertChargeForRequest(nextRequest, UUID.randomUUID(), attempt))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> {
              assertThat(failure.sqlState()).isEqualTo("23514");
              assertThat(failure).hasMessageContaining("Capacity evidence source is unavailable");
            });
    assertThat(dsl.fetchSingle(retainedChargeSql, tenant).intoMap()).isEqualTo(released.intoMap());
    insertChargeForRequest(nextRequest, attempt);
    var retained =
        dsl.fetchSingle(
            "SELECT account_send_state, capacity_rearm_fence, mutation_digest"
                + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id = ?",
            nextRequest.admissionAttemptId());
    assertThat(retained.get("account_send_state", String.class)).isEqualTo("UNCLAIMED");
    assertThat(retained.get("capacity_rearm_fence", Long.class))
        .isEqualTo(nextRequest.capacityRearmFence());
    assertThat(retained.get("mutation_digest", String.class))
        .isEqualTo(nextRequest.mutationDigest());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void abandonedAccountSendClaimSettlesWhileAllOperationSlotsAreOccupied(boolean pauseSameOwner)
      throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var request = controlledCapacity.request();
    var selected =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence());
    var raw = fixture.dsl();
    var claimUpdated = new AtomicBoolean();
    var crossedCommit = new AtomicBoolean();
    var inventoryLockRequested = new AtomicBoolean();
    var settlementAttempts = new java.util.concurrent.atomic.AtomicInteger();
    var commitReached = new CountDownLatch(1);
    var allowCommitReturn = new CountDownLatch(1);
    var settlementRetryEntered = new CountDownLatch(1);
    var allowSettlementRetry = new CountDownLatch(1);
    var settlementUpdated = new CountDownLatch(1);
    var allowSettlementCommit = new CountDownLatch(1);
    var pausedOwnerRead = new CountDownLatch(1);
    int otherSlots =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1;
    var otherSlotsAdmitted = new CountDownLatch(otherSlots);
    var releaseOtherSlots = new CompletableFuture<Void>();
    try (AutoCloseable capacityDrain =
            CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest
                ::awaitAllOperationSlots;
        var workers = Executors.newVirtualThreadPerTaskExecutor();
        var caller = Context.current().withCancellation()) {
      var busy = new ArrayList<SlotHolder>();
      try (AutoCloseable cleanup =
          () -> {
            allowCommitReturn.countDown();
            allowSettlementRetry.countDown();
            allowSettlementCommit.countDown();
            releaseSlotHolders(releaseOtherSlots, busy);
          }) {
        for (int slot = 0; slot < otherSlots; slot++) {
          busy.add(startSlotHolder(workers, otherSlotsAdmitted, releaseOtherSlots));
        }
        assertThat(otherSlotsAdmitted.await(2, TimeUnit.SECONDS)).isTrue();
        TransactionListener delayedResult =
            new TransactionListener() {
              @Override
              public void commitEnd(TransactionContext context) {
                if (claimUpdated.get() && crossedCommit.compareAndSet(false, true)) {
                  commitReached.countDown();
                  try {
                    allowCommitReturn.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                        "Controlled commit return was interrupted", interrupted);
                  }
                }
              }
            };
        var transientFailure =
            new DefaultExecuteListener() {
              @Override
              public void resultEnd(ExecuteContext context) {
                String sql = context.sql();
                var result = context.result();
                if (pauseSameOwner
                    && sql != null
                    && sql.contains(
                        "executor_fence, region_epoch, paused FROM game_session_region_runtime_status")
                    && result != null
                    && !result.isEmpty()
                    && Boolean.TRUE.equals(result.getFirst().get("paused", Boolean.class))) {
                  pausedOwnerRead.countDown();
                }
              }

              @Override
              public void executeEnd(ExecuteContext context) {
                String sql = context.sql();
                if (sql != null && sql.contains("account_send_skipped_at=clock_timestamp()")) {
                  assertThat(context.rows()).isEqualTo(1);
                  settlementUpdated.countDown();
                  try {
                    if (!allowSettlementCommit.await(4, TimeUnit.SECONDS))
                      throw new AssertionError("Exact settlement commit gate was not released");
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                        "Controlled settlement commit was interrupted", interrupted);
                  }
                }
                if (sql != null
                    && sql.contains(
                        "UPDATE game_session_capacity_evidence_charge SET account_send_state = CASE")
                    && sql.contains("RETURNING account_send_state")) {
                  claimUpdated.set(true);
                }
              }

              @Override
              public void executeStart(ExecuteContext context) {
                String sql = context.sql();
                if (sql != null
                    && sql.contains("game_session_canonical_binding_inventory_clock")
                    && sql.contains("FOR UPDATE")) {
                  inventoryLockRequested.set(true);
                }
                if (sql != null && sql.contains("account_send_skipped_at=clock_timestamp()")) {
                  if (settlementAttempts.incrementAndGet() <= 2) {
                    throw new org.jooq.exception.DataAccessException(
                        "Controlled local SQL failure");
                  }
                  settlementRetryEntered.countDown();
                  try {
                    if (!allowSettlementRetry.await(4, TimeUnit.SECONDS))
                      throw new AssertionError("Exact settlement saturation gate was not released");
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                        "Controlled settlement retry was interrupted", interrupted);
                  }
                }
              }
            };
        var hooked = DSL.using(raw.configuration().derive(delayedResult).derive(transientFailure));
        var owner =
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                hooked, ownerClient, catalog, CLOCK, tags);
        Future<SendDisposition> abandoned =
            workers.submit(() ->
                caller.call(
                    () -> owner.authorizeAccountSend(source, request, selected, deadline())));
        assertThat(commitReached.await(2, TimeUnit.SECONDS)).isTrue();
        caller.cancel(new TimeoutException("Controlled loss after acknowledged SQL commit"));
        assertThatThrownBy(() -> abandoned.get(2, TimeUnit.SECONDS))
            .hasCauseInstanceOf(IllegalStateException.class);
        var binding = source.candidate().bindingIdentity();
        String updatePause =
            "UPDATE game_session_region_runtime_status SET paused=? "
                + "WHERE (tenant_id,game_instance_id,region_id)=(?,?,?) AND executor_fence=?";
        if (pauseSameOwner) {
          assertThat(
                  raw.execute(
                      updatePause,
                      true,
                      binding.tenantId(),
                      binding.gameInstanceId(),
                      binding.regionId(),
                      selected.fence()))
              .isEqualTo(1);
        }
        allowCommitReturn.countDown();
        if (pauseSameOwner) {
          assertThat(pausedOwnerRead.await(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(settlementRetryEntered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(crossedCommit).isTrue();
        assertThat(inventoryLockRequested).isFalse();
        assertThat(settlementAttempts.get()).isEqualTo(3);
        assertThatThrownBy(() ->
                CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                    CLOCK, Long.MAX_VALUE, operation -> null))
            .isInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        allowSettlementRetry.countDown();
        assertThat(settlementUpdated.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(
                raw.fetchSingle(
                        "SELECT account_send_state FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                        request.admissionAttemptId())
                    .get(0, String.class))
            .isEqualTo("MAY_HAVE_SENT");
        assertThatThrownBy(() ->
                CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                    CLOCK, Long.MAX_VALUE, operation -> null))
            .isInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        allowSettlementCommit.countDown();
        org.awaitility.Awaitility.await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() ->
                assertThat(
                        raw.fetchSingle(
                                "SELECT account_send_state, account_send_skipped_at, account_denial_id"
                                    + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id = ?",
                                request.admissionAttemptId())
                            .intoMap())
                    .containsEntry("account_send_state", "RELEASED_UNSENT")
                    .containsEntry("account_denial_id", null)
                    .satisfies(row -> assertThat(row.get("account_send_skipped_at")).isNotNull()));
        if (pauseSameOwner) {
          assertThat(
                  raw.fetchSingle(
                          "SELECT paused FROM game_session_region_runtime_status"
                              + " WHERE (tenant_id,game_instance_id,region_id)=(?,?,?) AND executor_fence=?",
                          binding.tenantId(),
                          binding.gameInstanceId(),
                          binding.regionId(),
                          selected.fence())
                      .get(0, Boolean.class))
              .isTrue();
        }
        org.awaitility.Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .until(() -> {
              try {
                CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                    CLOCK, Long.MAX_VALUE, operation -> null);
                return true;
              } catch (
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable
                      unavailable) {
                return false;
              }
            });
        assertThat(inventoryLockRequested)
            .as("settlement never takes the inventory lock, including before releasing its permit")
            .isFalse();
      }
    }
  }

  @Test
  void committedButUninvokedAccountClaimReleasesOnlyItsActiveCapacitySlot(
      @TempDir Path tlsDirectory) throws Exception {
    repairAccountMember();
    bridge(false, 1, 134217728L, 2);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var owner = capacityOwner();
    var request = controlledCapacity.request();
    var selected =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence());
    var channel = mock(ManagedChannel.class);
    var channels = mock(GrpcChannelFactory.class);
    var endpoints = new ServiceEndpointsProperties();
    String target = "localhost:65535";
    endpoints.setAccountService(target);
    when(channels.buildChannelWithoutRetries(eq("dns:///" + target), eq(6565), any(), eq(true)))
        .thenReturn(channel);
    var dsl = fixture.dsl();
    String rowSql =
        "SELECT * FROM game_session_capacity_evidence_charge WHERE admission_attempt_id = ?";
    try (var inventoryLock =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password());
        var client =
            new AccountTenantCapacityClient(
                endpoints,
                LoopbackMtlsTestPki.placeholderTls(tlsDirectory),
                channels,
                request.targetNamespace(),
                CLOCK)) {
      inventoryLock.setSchema(dsl.fetchSingle("SELECT current_schema()").get(0, String.class));
      inventoryLock.setAutoCommit(false);
      DSL.using(inventoryLock, SQLDialect.POSTGRES).execute("SET LOCAL lock_timeout = '2s'");
      client.init();
      int otherSlotCount =
          CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1;
      var otherSlotsAdmitted = new CountDownLatch(otherSlotCount);
      var releaseOtherSlots = new CompletableFuture<Void>();
      try (AutoCloseable capacityDrain =
              CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest
                  ::awaitAllOperationSlots;
          var workers = Executors.newVirtualThreadPerTaskExecutor();
          var context = Context.current().withCancellation()) {
        var busy = new ArrayList<SlotHolder>();
        var probe = new AtomicReference<RuntimeException>();
        try (AutoCloseable cleanup = () -> releaseSlotHolders(releaseOtherSlots, busy)) {
          for (int slot = 0; slot < otherSlotCount; slot++) {
            busy.add(startSlotHolder(workers, otherSlotsAdmitted, releaseOtherSlots));
          }
          assertThat(otherSlotsAdmitted.await(2, TimeUnit.SECONDS)).isTrue();
          assertThatThrownBy(() ->
                  context.call(() ->
                      client.commitWithOwnedSendBoundary(
                          request,
                          OperationDeadline.start(CLOCK, deadline()),
                          deadline -> {
                            var claim =
                                owner.authorizeAccountSendOwned(
                                    source, request, selected, deadline);
                            try {
                              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                                  CLOCK, Long.MAX_VALUE, operation -> null);
                            } catch (RuntimeException saturated) {
                              probe.set(saturated);
                            }
                            // The exact mapping already exists. Unrelated inventory work cannot
                            // strand the local no-send witness behind its global revision lock.
                            try {
                              CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(
                                  DSL.using(inventoryLock, SQLDialect.POSTGRES));
                            } catch (RuntimeException | Error setupFailure) {
                              claim.finish().accept(false);
                              throw setupFailure;
                            }
                            context.cancel(new TimeoutException("Controlled expiry after commit"));
                            return claim;
                          })))
              .isInstanceOfSatisfying(
                  SendClaimNotInvoked.class,
                  skipped -> {
                    assertThat(skipped.getStatus().getCode())
                        .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                    assertThat(skipped.matches(request)).isTrue();
                    org.awaitility.Awaitility.await()
                        .atMost(5, TimeUnit.SECONDS)
                        .untilAsserted(() ->
                            assertThat(
                                    dsl.fetchSingle(rowSql, request.admissionAttemptId()).intoMap())
                                .containsEntry("account_send_state", "RELEASED_UNSENT")
                                .containsEntry("account_denial_id", null)
                                .satisfies(row ->
                                    assertThat(row.get("account_send_skipped_at")).isNotNull()));
                    var released = dsl.fetchSingle(rowSql, request.admissionAttemptId());

                    assertThatThrownBy(() ->
                            dsl.execute(
                                "UPDATE game_session_capacity_evidence_charge"
                                    + " SET account_send_state='MAY_HAVE_SENT'"
                                    + " WHERE admission_attempt_id=?",
                                request.admissionAttemptId()))
                        .isInstanceOfSatisfying(
                            org.jooq.exception.DataAccessException.class,
                            failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
                    assertThat(dsl.fetchSingle(rowSql, request.admissionAttemptId()).intoMap())
                        .isEqualTo(released.intoMap());
                  });
          assertThat(probe.get())
              .isInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
          var slotsField =
              CanonicalGameplayOriginalNewCapacityExecutionBudget.class.getDeclaredField(
                  "OPERATIONS");
          slotsField.setAccessible(true);
          var slots = (java.util.concurrent.Semaphore) slotsField.get(null);
          org.awaitility.Awaitility.await()
              .atMost(5, TimeUnit.SECONDS)
              .untilAsserted(() -> assertThat(slots.availablePermits()).isEqualTo(1));
        }
      }
      inventoryLock.rollback();
      verify(channel, never()).newCall(any(), any());
    }
  }

  @Test
  void releasedSendClaimRefusesExactRetryButAllowsFreshCharge() throws Exception {
    repairAccountMember();
    bridge(false, 1, 134217728L, 2);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var owner = capacityOwner();
    var request = controlledCapacity.request();
    var selected =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence());
    var dsl = fixture.dsl();
    String stateSql =
        "SELECT account_send_state FROM game_session_capacity_evidence_charge"
            + " WHERE admission_attempt_id=?";
    long evidenceCutoff = request.evidence().expiresAt().toEpochMilli();
    try (AutoCloseable capacityDrain =
        CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest::awaitAllOperationSlots) {
      var originalClaim =
          owner.authorizeAccountSendOwned(
              source, request, selected, OperationDeadline.start(CLOCK, evidenceCutoff));
      try {
        assertThat(originalClaim.disposition()).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      } finally {
        originalClaim.finish().accept(false);
      }
      org.awaitility.Awaitility.await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() ->
              assertThat(
                      dsl.fetchSingle(stateSql, request.admissionAttemptId()).get(0, String.class))
                  .isEqualTo("RELEASED_UNSENT"));
    }

    try (AutoCloseable capacityDrain =
        CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest::awaitAllOperationSlots) {
      var releasedRetry =
          owner.authorizeAccountSendOwned(
              source, request, selected, OperationDeadline.start(CLOCK, evidenceCutoff));
      try {
        assertThat(releasedRetry.disposition()).isEqualTo(SendDisposition.EXPIRED_UNSENT);
      } finally {
        releasedRetry.finish().accept(false);
      }
    }
    assertThat(CLOCK.millis())
        .as("the exact retry remained inside the original capacity evidence window")
        .isLessThan(evidenceCutoff);
    assertThat(
            dsl.fetchSingle(
                    "SELECT account_send_evidence_expires_at > clock_timestamp()"
                        + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                    request.admissionAttemptId())
                .get(0, Boolean.class))
        .as("the durable send window remained live through the exact retry")
        .isTrue();

    var nextRequest = freshChargeRequest(request);
    assertThat(nextRequest.evidence().evaluationIdentity())
        .isNotEqualTo(request.evidence().evaluationIdentity());
    assertThat(owner.precharge(source, nextRequest, selected, deadline())).isNull();
    try (AutoCloseable capacityDrain =
        CanonicalGameplayOriginalNewCapacityExecutionOwnerIntegrationTest::awaitAllOperationSlots) {
      var freshRetry =
          owner.authorizeAccountSendOwned(
              source,
              nextRequest,
              selected,
              OperationDeadline.start(CLOCK, nextRequest.evidence().expiresAt().toEpochMilli()));
      try {
        assertThat(freshRetry.disposition()).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      } finally {
        freshRetry.finish().accept(false);
      }
      org.awaitility.Awaitility.await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() ->
              assertThat(
                      dsl.fetchSingle(stateSql, nextRequest.admissionAttemptId())
                          .get(0, String.class))
                  .isEqualTo("RELEASED_UNSENT"));
    }
    var retainedStates =
        dsl.fetch(
                "SELECT admission_attempt_id, account_send_state"
                    + " FROM game_session_capacity_evidence_charge WHERE tenant_id=?",
                request.identity().tenantId())
            .intoMap(row -> row.get(0, UUID.class), row -> row.get(1, String.class));
    assertThat(retainedStates)
        .containsExactlyInAnyOrderEntriesOf(
            java.util.Map.of(
                request.admissionAttemptId(), "RELEASED_UNSENT",
                nextRequest.admissionAttemptId(), "RELEASED_UNSENT"));
  }

  @Test
  void lateRearmRecordsTerminalExpiryWithoutRewritingEarlyRelease() throws Exception {
    repairAccountMember();
    bridge(false, 1, 134217728L, 2);
    var sql = fixture.dsl();
    var attempt = controlledCapacity.request().admissionAttemptId();
    var earlyRelease =
        sql.fetchSingle(
            """
            UPDATE game_session_capacity_evidence_charge SET account_send_state = 'RELEASED_UNSENT'
            WHERE admission_attempt_id = ? AND account_send_state = 'UNCLAIMED'
            RETURNING account_unsent_released_at, account_send_evidence_expires_at
            """,
            attempt);
    var releasedAt = earlyRelease.get("account_unsent_released_at", java.time.OffsetDateTime.class);
    var expiresAt =
        earlyRelease.get("account_send_evidence_expires_at", java.time.OffsetDateTime.class);
    assertThat(releasedAt).isBefore(expiresAt);

    // The statement sees a live window, then the SQL trigger observes expiry before granting it.
    var decision =
        sql.fetchOne(
            """
            WITH late AS MATERIALIZED (
                SELECT pg_sleep_until(account_send_evidence_expires_at + INTERVAL '1 millisecond')
                FROM game_session_capacity_evidence_charge
                WHERE admission_attempt_id = ? AND statement_timestamp() < account_send_evidence_expires_at
            )
            UPDATE game_session_capacity_evidence_charge SET account_send_state = 'MAY_HAVE_SENT'
            FROM late WHERE admission_attempt_id = ? AND account_send_state = 'RELEASED_UNSENT'
            RETURNING account_send_state, account_unsent_released_at, account_send_expiry_confirmed_at
            """,
            attempt,
            attempt);
    assertThat(decision)
        .as("fixture must start the rearm statement before the SQL evidence window closes")
        .isNotNull();
    assertThat(decision.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
    assertThat(decision.get("account_unsent_released_at", java.time.OffsetDateTime.class))
        .isEqualTo(releasedAt);
    var confirmedAt =
        decision.get("account_send_expiry_confirmed_at", java.time.OffsetDateTime.class);
    assertThat(confirmedAt).isAfterOrEqualTo(expiresAt);
    assertThatThrownBy(() ->
            sql.execute(
                "UPDATE game_session_capacity_evidence_charge SET account_send_state = 'MAY_HAVE_SENT'"
                    + " WHERE admission_attempt_id = ?",
                attempt))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
    assertThat(
            sql.fetchSingle(
                    "SELECT account_send_expiry_confirmed_at"
                        + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id = ?",
                    attempt)
                .get(0, java.time.OffsetDateTime.class))
        .isEqualTo(confirmedAt);
  }

  private static void awaitAllOperationSlots() {
    var slots =
        (java.util.concurrent.Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    org.awaitility.Awaitility.await()
        .atMost(5, TimeUnit.SECONDS)
        .until(() ->
            slots.availablePermits()
                == CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS);
  }

  private static void releaseSlotHolders(
      CompletableFuture<Void> release, Iterable<SlotHolder> holders) throws Exception {
    release.complete(null);
    Throwable failure = null;
    for (var holder : holders) {
      try {
        holder.awaitExit();
      } catch (Exception | AssertionError cleanupFailure) {
        if (failure == null) failure = cleanupFailure;
        else failure.addSuppressed(cleanupFailure);
      }
    }
    if (failure instanceof Exception exception) throw exception;
    if (failure instanceof AssertionError assertion) throw assertion;
  }

  private static SlotHolder startSlotHolder(
      ExecutorService workers, CountDownLatch admitted, CompletableFuture<Void> release) {
    return startSlotHolder(workers, admitted, release, false);
  }

  private static SlotHolder startSlotHolder(
      ExecutorService workers,
      CountDownLatch admitted,
      CompletableFuture<Void> release,
      boolean background) {
    var callbackThread = new CompletableFuture<Thread>();
    var released = new CompletableFuture<CompletableFuture<?>>();
    var caller =
        workers.submit(() -> {
          try {
            java.util.function.Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Void>
                hold =
                    operation -> {
                      released.complete(physicalRelease(operation));
                      callbackThread.complete(Thread.currentThread());
                      admitted.countDown();
                      release.join();
                      return null;
                    };
            if (background) {
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                  CLOCK, Long.MAX_VALUE, hold);
            } else {
              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(CLOCK, Long.MAX_VALUE, hold);
            }
          } catch (CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable expired) {
            // The caller can time out while the entered callback still owns its permit.
            if (!callbackThread.isDone()) throw expired;
          }
        });
    return new SlotHolder(caller, callbackThread, released);
  }

  // The callback overload is for background admission, which only allows two slots.
  private static CompletableFuture<?> physicalRelease(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return (CompletableFuture<?>)
        java.util.Objects.requireNonNull(
            ReflectionTestUtils.getField(budget, "physicallyReleased"));
  }

  private record SlotHolder(
      Future<?> caller,
      CompletableFuture<Thread> callbackThread,
      CompletableFuture<CompletableFuture<?>> physicalRelease) {
    void awaitExit() throws Exception {
      try (AutoCloseable cleanup = this::awaitEnteredWorker) {
        caller.get(2, TimeUnit.SECONDS);
      }
    }

    private void awaitEnteredWorker() throws InterruptedException {
      Thread worker = callbackThread.getNow(null);
      if (worker == null) return;
      assertThat(worker.join(Duration.ofSeconds(2)))
          .as("physical slot holder exited after release")
          .isTrue();
      assertThat(physicalRelease.getNow(null))
          .as("physical slot holder returned its operation permit")
          .succeedsWithin(Duration.ofSeconds(2));
    }
  }

  private Request freshChargeRequest(Request original) {
    // Model an independently observed Account evidence bundle for the new attempt. Keep the
    // original request object and its exact evidence untouched for exact-retry assertions.
    var freshEvidenceRequest =
        CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacityForOrigin(
                inventory.readOriginalNewFinalAdmissionSource(decision),
                CLOCK,
                original.identity().requestId())
            .request();
    return new Request(
            original.identity(),
            UUID.randomUUID(),
            original.capacityRearmFence() + 1,
            original.targetNamespace(),
            original.context(),
            original.operation(),
            original.priorShape(),
            original.requestedShape(),
            freshEvidenceRequest.evidence(),
            original.capacityDelta(),
            null)
        .withDigest();
  }

  private void insertChargeForRequest(Request request, UUID sourceAttempt) {
    insertChargeForRequest(request, request.identity().requestId(), sourceAttempt);
  }

  private void insertChargeForRequest(Request request, UUID rowRequestId, UUID sourceAttempt) {
    fixture
        .dsl()
        .execute(
            "INSERT INTO game_session_capacity_evidence_charge"
                + " (admission_attempt_id, tenant_id, request_id, admission_id,"
                + " capacity_rearm_fence, mutation_digest, candidate_digest,"
                + " selected_owner_id, selected_owner_fence, reserved_binding_bytes,"
                + " account_send_state, account_send_evidence_expires_at)"
                + " SELECT ?, tenant_id, ?, admission_id, ?, ?, candidate_digest, selected_owner_id,"
                + " selected_owner_fence, reserved_binding_bytes,"
                + " 'UNCLAIMED', CAST(? AS timestamptz)"
                + " FROM game_session_capacity_evidence_charge"
                + " WHERE admission_attempt_id = ?",
            request.admissionAttemptId(),
            rowRequestId,
            request.capacityRearmFence(),
            request.mutationDigest(),
            java.time.OffsetDateTime.ofInstant(
                request.evidence().expiresAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                java.time.ZoneOffset.UTC),
            sourceAttempt);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,134217728", "128,1048576"})
  void lastPrechargedCapacityEvidenceSlotSurvivesFullBudgetAndSameAttemptReplay(
      int maximumRecords, long maximumBindingBytes) throws Exception {
    repairAccountMember();
    bridge(false, maximumRecords, maximumBindingBytes);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var owner = capacityOwner();
    var selected =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence());

    // The initial charge happened in bridge(); the exact replay is idempotent even at capacity.
    owner.precharge(source, controlledCapacity.request(), selected, deadline());
    authorizeKnownAccountSend(source);
    var original = controlledCapacity.request();
    var unsupported =
        new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request(
                original.identity(),
                UUID.randomUUID(),
                original.capacityRearmFence(),
                original.targetNamespace(),
                original.context(),
                original.operation(),
                original.priorShape(),
                new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Shape(
                    2, 0, 0),
                original.evidence(),
                2L,
                null)
            .withDigest();
    unsupported.requireCommittable();
    assertThatThrownBy(() -> owner.precharge(source, unsupported, selected, deadline()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Exact original NEW capacity request required");
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id"
                        + " = ?",
                    unsupported.admissionAttemptId()))
        .isNull();
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE tenant_id ="
                        + " ?",
                    controlledCapacity.request().identity().tenantId())
                .get(0, Long.class))
        .isEqualTo(1L);

    // A fresh attempt for the exact request reaches the SQL budget trigger itself.
    var nextCharge = freshChargeRequest(original);
    assertThatThrownBy(() -> insertChargeForRequest(nextCharge, original.admissionAttemptId()))
        .isInstanceOfSatisfying(
            org.jooq.exception.DataAccessException.class,
            failure -> {
              assertThat(failure.sqlState()).isEqualTo("23514");
              assertThat(failure).hasMessageContaining("Capacity evidence budget is exhausted");
            });

    var refusedRequest = anotherAttempt(controlledCapacity.request());
    assertThatThrownBy(() -> owner.precharge(source, refusedRequest, selected, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id"
                        + " = ?",
                    refusedRequest.admissionAttemptId()))
        .isNull();
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT 1 FROM game_session_original_new_capacity_execution WHERE"
                        + " admission_attempt_id = ?",
                    refusedRequest.admissionAttemptId()))
        .isNull();
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    String refusedKey =
        "session:game:capacity-execution:{"
            + assignment.tenantGameplayTag()
            + "}:"
            + refusedRequest.admissionAttemptId();
    assertThat(admin.type(ascii(refusedKey))).isEqualTo("none");

    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity)) {
      owner.authorize(
          source, template, controlledAccountOpen(), issuerOpen(), controlledCapacity, deadline());
    }
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " admission_attempt_id = ?",
                    controlledCapacity.request().admissionAttemptId())
                .get(0, String.class))
        .isEqualTo("AUTHORIZED");
    assertThat(admin.type(ascii(capacityKey(assignment)))).isEqualTo("hash");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE tenant_id ="
                        + " ?",
                    controlledCapacity.request().identity().tenantId())
                .get(0, Long.class))
        .isEqualTo(1L);
  }

  @Test
  void missingExecutionCannotBeReinstalledFromTheRetainedSqlDispatchOrUsedAsNoCommit()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    String key =
        "session:game:capacity-execution:{"
            + assignment.tenantGameplayTag()
            + "}:"
            + controlledCapacity.request().admissionAttemptId();
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    admin.del(ascii(key));
    String rows = sqlImage();
    var physical = physicalImage();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(source, template, account, issuer, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(admin.type(ascii(key))).isEqualTo("none");
    assertThat(admin.get(ascii(installation.sessionKey())))
        .containsExactly(source.candidate().canonicalBytes());
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void failedInstallConnectPreservesChargeAndAllowsTheOriginalInstall() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    RedisClient failedClient = mock(RedisClient.class);
    when(failedClient.connect(ByteArrayCodec.INSTANCE))
        .thenThrow(new IllegalStateException("Controlled connection failure"));
    var failedOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(), failedClient, catalog, CLOCK, tags);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    String key =
        "session:game:capacity-execution:{"
            + assignment.tenantGameplayTag()
            + "}:"
            + controlledCapacity.request().admissionAttemptId();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity)) {
      var account = controlledAccountOpen();
      var issuer = issuerOpen();
      String before = sqlImage();
      assertThatThrownBy(() ->
              failedOwner.authorize(
                  source, template, account, issuer, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class);
      verify(failedClient, times(1)).connect(ByteArrayCodec.INSTANCE);
      assertThat(
              fixture
                  .dsl()
                  .fetchOne(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE execution_digest = ?",
                      controlledCapacity.digest()))
          .isNull();
      assertThat(admin.type(ascii(key))).isEqualTo("none");
      assertThat(sqlImage()).isEqualTo(before);

      capacityOwner().authorize(source, template, account, issuer, controlledCapacity, deadline());
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE execution_digest = ?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("AUTHORIZED");
      assertThat(admin.type(ascii(key))).isEqualTo("hash");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void concurrentRetainedClosureReplaysAfterServingRetirementOnlyWithPermanentProof(
      boolean keepTombstone) throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var initialReadDone = new java.util.concurrent.CountDownLatch(1);
    var continueFirstClose = new java.util.concurrent.CountDownLatch(1);
    var executionReads = new java.util.concurrent.atomic.AtomicInteger();
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    byte[] tombstoneKey = ascii(capacityKey(assignment));
    var listener =
        new org.jooq.impl.DefaultExecuteListener() {
          @Override
          public void resultEnd(org.jooq.ExecuteContext ctx) {
            String sql = ctx.sql();
            if (sql == null
                || !sql.startsWith("SELECT * FROM game_session_original_new_capacity_execution"))
              return;
            int read = executionReads.incrementAndGet();
            if (read == 2 && !keepTombstone) {
              assertThat(admin.pexpire(tombstoneKey, 0)).isTrue();
              assertThat(admin.type(tombstoneKey)).isEqualTo("none");
            }
            if (read != 1) return;
            initialReadDone.countDown();
            try {
              if (!continueFirstClose.await(4, java.util.concurrent.TimeUnit.SECONDS))
                throw new AssertionError("Exact close race gate was not released");
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError(interrupted);
            }
          }
        };
    var waitingDsl =
        org.jooq.impl.DSL.using(
            fixture
                .dsl()
                .configuration()
                .derive(new org.jooq.impl.DefaultExecuteListenerProvider(listener)));
    var waitingOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            waitingDsl, ownerClient, catalog, CLOCK, tags);
    byte[] sessionKey =
        ascii(
            CanonicalGameplaySessionRedisKeys.session(
                assignment, source.candidate().bindingIdentity().bindingRef()));
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var first =
          workers.submit(() ->
              waitingOwner.closeOriginalAttempt(
                  controlledCapacity.request(), controlledCapacity.reservation()));
      try {
        assertThat(initialReadDone.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(first.isDone()).isFalse();
        capacityOwner()
            .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
        var retained =
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation());
        assertThat(retained.disposition()).isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
        assertThat(admin.pexpire(sessionKey, 0)).isTrue();
        assertThat(admin.type(sessionKey)).isEqualTo("none");
      } finally {
        continueFirstClose.countDown();
      }
      if (keepTombstone) {
        first.get(6, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(
                capacityOwner()
                    .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                    .disposition())
            .isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
      } else {
        assertThatThrownBy(() -> first.get(6, java.util.concurrent.TimeUnit.SECONDS))
            .isInstanceOf(java.util.concurrent.ExecutionException.class)
            .cause()
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW capacity execution is indeterminate")
            // The second retained SQL read removed this exact Redis execution hash. Refusal
            // must come from reading its missing persistent tombstone, not the budget.
            .hasStackTraceContaining(
                CanonicalGameplayOriginalNewCapacityExecutionOwner.class.getName()
                    + ".readExecution");
        assertThat(admin.type(tombstoneKey)).isEqualTo("none");
      }
      assertThat(executionReads.get()).isGreaterThanOrEqualTo(2);
    }
  }

  @Test
  void boundCapacityTemplateFinalizesWhileExecutionRemainsAuthorized() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity)) {
      capacityOwner()
          .authorize(
              source,
              template,
              controlledAccountOpen(),
              issuerOpen(),
              controlledCapacity,
              deadline());
      // The caller owns the readback; close it so its session bytes and handle are wiped.
      try (var readback =
          finalOwner()
              .finalizeOriginalNewOnce(
                  source,
                  template,
                  controlledAccountOpen(),
                  issuerOpen(),
                  controlledCapacity,
                  deadline())) {
        assertThat(readback).isNotNull();
      }
    }
  }

  @Test
  void recreatedCapacityOwnerClosesExactAttemptAndRejectsDelayedFinalCas() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity)) {
      var authorized = capacityOwner();
      authorized.authorize(
          source, template, controlledAccountOpen(), issuerOpen(), controlledCapacity, deadline());
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution"
                          + " WHERE execution_digest = ?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("AUTHORIZED");
      var recreated = capacityOwner();
      recreated.closeOriginalAttempt(
          controlledCapacity.request(), controlledCapacity.reservation());
      var proof =
          recreated.readExact(controlledCapacity.request(), controlledCapacity.reservation());
      assertThat(proof.disposition()).isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
      assertThat(proof.currentOwnerFence())
          .isGreaterThanOrEqualTo(controlledCapacity.selectedOwnerFence());
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      source,
                      template,
                      controlledAccountOpen(),
                      issuerOpen(),
                      controlledCapacity,
                      deadline()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(
              recreated
                  .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                  .canonicalReadback())
          .containsExactly(proof.canonicalReadback());
    }
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    assertThat(
            admin.get(
                ascii(
                    CanonicalGameplaySessionRedisKeys.session(
                        assignment, source.candidate().bindingIdentity().bindingRef()))))
        .containsExactly(source.candidate().canonicalBytes());
  }

  @Test
  void changedExecutionCandidateRefusesBeforeCreatingSqlDispatchCustody() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var changed =
        new net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution(
            controlledCapacity.request(),
            controlledCapacity.reservation(),
            controlledCapacity.transitionId(),
            "sha256:" + "0".repeat(64),
            controlledCapacity.selectedOwnerId(),
            controlledCapacity.selectedOwnerFence());
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var sqlBefore = sqlImage();
    var physicalBefore = physicalImage();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template()) {
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(source, template, accountOpen, issuerOpen, changed, deadline()))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(sqlImage()).isEqualTo(sqlBefore);
    assertThat(physicalImage()).isEqualTo(physicalBefore);
  }

  @Test
  void invalidInstallInputsRefuseBeforeCreatingSqlDispatchCustody() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    String sqlBefore = sqlImage();
    Map<String, String> physicalBefore = physicalImage();
    String capacityKey = capacityKey(assignment);

    assertThatThrownBy(() ->
            capacityOwner()
                .authorize(source, null, accountOpen, issuerOpen, controlledCapacity, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest = ?",
                    controlledCapacity.digest()))
        .isNull();
    assertThat(admin.type(ascii(capacityKey))).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(sqlBefore);
    assertThat(physicalImage()).isEqualTo(physicalBefore);

    var mismatchedTemplateExecution =
        new net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution(
            controlledCapacity.request(),
            controlledCapacity.reservation(),
            controlledCapacity.transitionId(),
            controlledCapacity.candidateDigest(),
            controlledCapacity.selectedOwnerId() + "-other",
            controlledCapacity.selectedOwnerFence());
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var mismatchedTemplate = template.bindCapacityExecution(mismatchedTemplateExecution)) {
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(
                      source,
                      mismatchedTemplate,
                      accountOpen,
                      issuerOpen,
                      controlledCapacity,
                      deadline()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest = ?",
                    controlledCapacity.digest()))
        .isNull();
    assertThat(admin.type(ascii(capacityKey))).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(sqlBefore);
    assertThat(physicalImage()).isEqualTo(physicalBefore);
  }

  private void retainExactOriginSendWitness(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayCapacityOrigin origin) {
    var claim =
        capacityOwner()
            .authorizeAccountSendOwned(
                source,
                origin.request(),
                new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                    origin.selectedOwnerId(), origin.selectedOwnerFence()),
                OperationDeadline.start(CLOCK, deadline()),
                origin);
    assertThat(claim.disposition())
        .isEqualTo(
            net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
                .AUTHORIZE_NEW);
    claim.finish().accept(true);
  }

  @Test
  void acknowledgedOriginInstallResumesExactFinalWithoutRedisInstallReplay() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var origin = prepareControlledOrigin(source);
    retainExactOriginSendWitness(source, origin);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      capacityOwner()
          .authorizeWithOrigin(
              source,
              bound,
              account,
              issuer,
              controlledCapacity,
              OperationDeadline.start(CLOCK, deadline()),
              origin);
      var assignment = tags.assignmentForTransition(fixture.transitionId());
      var executionKey = ascii(capacityKey(assignment));
      assertThat(admin.hget(executionKey, ascii("state"))).containsExactly(ascii("AUTHORIZED"));
      assertThat(admin.get(ascii(installation.sessionKey())))
          .containsExactly(source.candidate().canonicalBytes());
      var executionBeforeRetry =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT status, xmin::text AS revision FROM"
                      + " game_session_original_new_capacity_execution WHERE execution_digest = ?",
                  controlledCapacity.digest());
      assertThat(executionBeforeRetry.get("status", String.class)).isEqualTo("AUTHORIZED");

      // A recreated owner resumes after acknowledged INSTALL and before the first FINAL.
      var restarted = capacityOwner();
      String retainedBeforeOrdinary = sqlImage();
      Map<String, String> physicalBeforeOrdinary = physicalImage();
      assertThatThrownBy(() -> restarted.requireOrdinaryAdmission(origin.request(), deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact capacity origin custody unavailable");
      assertThatThrownBy(() ->
              restarted.authorize(source, bound, account, issuer, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact capacity origin custody unavailable");
      assertThat(sqlImage()).isEqualTo(retainedBeforeOrdinary);
      assertThat(physicalImage()).isEqualTo(physicalBeforeOrdinary);
      byte[] originKey = ascii(origin.redisKey());
      String originImageQuery =
          "SELECT to_jsonb(o)::text,xmin::text FROM game_session_original_new_capacity_origin o"
              + " WHERE admission_attempt_id=?";
      var originBeforeRetry =
          fixture.dsl().fetchSingle(originImageQuery, origin.request().admissionAttemptId());
      byte[] originBeforeTtl =
          CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, originKey);
      byte[] executionBeforeTtl =
          CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, executionKey);
      var expiringOrigin = java.nio.ByteBuffer.wrap(originKey);
      var observedTtl = new AtomicReference<Long>();
      var mutationCalls = new java.util.concurrent.atomic.AtomicInteger();
      var ttlObserver =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              if (event.getCommand().getType() == CommandType.EVALSHA)
                mutationCalls.incrementAndGet();
            }

            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              var command = event.getCommand();
              if (command.getType() == CommandType.PTTL
                  && expiringOrigin.equals(command.getArgs().getFirstEncodedKey())
                  && command.getOutput().get() instanceof Long ttl) {
                observedTtl.set(ttl);
              }
            }
          };
      assertThat(admin.pexpire(originKey, 60_000)).isTrue();
      // Leave the fixture's EVALSHA permission in place for the negative check.
      ownerClient.addListener(ttlObserver);
      try {
        assertThatThrownBy(() ->
                restarted.authorizeWithOrigin(
                    source,
                    bound,
                    account,
                    issuer,
                    controlledCapacity,
                    OperationDeadline.start(CLOCK, deadline()),
                    origin))
            .isInstanceOf(IllegalStateException.class);
        // Lettuce wakes the caller just before it reports the command to listeners.
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(observedTtl.get()).isNotNull().isPositive());
      } finally {
        ownerClient.removeListener(ttlObserver);
        assertThat(admin.persist(originKey)).isTrue();
      }
      assertThat(mutationCalls).hasValue(0);
      assertThat(sqlImage()).isEqualTo(retainedBeforeOrdinary);
      assertThat(fixture.dsl().fetchSingle(originImageQuery, origin.request().admissionAttemptId()))
          .isEqualTo(originBeforeRetry);
      assertThat(
              CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
                  admin, originKey))
          .containsExactly(originBeforeTtl);
      assertThat(
              CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
                  admin, executionKey))
          .containsExactly(executionBeforeTtl);
      // Now remove the disposable fixture permission to prove healthy replay needs no EVALSHA.
      admin.aclSetuser(PRINCIPAL, new AclSetuserArgs().removeCommand(CommandType.EVALSHA));
      try {
        restarted.authorizeWithOrigin(
            source,
            bound,
            account,
            issuer,
            controlledCapacity,
            OperationDeadline.start(CLOCK, deadline()),
            origin);
      } finally {
        admin.aclSetuser(PRINCIPAL, new AclSetuserArgs().addCommand(CommandType.EVALSHA));
      }
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status, xmin::text AS revision FROM"
                          + " game_session_original_new_capacity_execution WHERE execution_digest ="
                          + " ?",
                      controlledCapacity.digest()))
          .isEqualTo(executionBeforeRetry);
      regionBinding.owner().revalidateOriginalNewFinalBinding(regionBinding.installation(), source);
      var finalOwner =
          restarted.bindFinalOwnerToOrigin(
              new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                  ownerClient, catalog, CLOCK, tags),
              origin,
              deadline());
      try (var actual =
          finalOwner.finalizeOriginalNewOnce(
              source, bound, account, issuer, controlledCapacity, deadline())) {
        inventory.commitOriginalNewFinalAdmission(actual);
        assertThat(admin.get(ascii(installation.sessionKey())))
            .containsExactly(actual.exactCanonicalBytes());
        assertThat(admin.hget(executionKey, ascii("state"))).containsExactly(ascii("COMMITTED"));
      }
    }
  }

  @Test
  void expiredRedisBudgetCannotDispatchOriginWithLongerCallerDeadline() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var origin = prepareControlledOrigin(source);
    retainExactOriginSendWitness(source, origin);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    Clock skewedClock = Clock.offset(CLOCK, Duration.ofSeconds(-10));
    var account = controlledAccountOpen(skewedClock);
    var issuer = issuerOpen();
    var skewedOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(), ownerClient, catalog, skewedClock, tags);
    long callerDeadline = CLOCK.millis() + 30_000L;
    var originKey = java.nio.ByteBuffer.wrap(ascii(origin.redisKey()));
    var evalshaCalls = new java.util.concurrent.atomic.AtomicInteger();
    var dispatchResult = new AtomicReference<Object>();
    var dispatchObserver =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            if (event.getCommand().getType() == CommandType.EVALSHA) evalshaCalls.incrementAndGet();
          }

          @Override
          public void commandSucceeded(CommandSucceededEvent event) {
            var command = event.getCommand();
            if (command.getType() == CommandType.EVALSHA
                && originKey.equals(command.getArgs().getFirstEncodedKey())) {
              dispatchResult.set(command.getOutput().get());
            }
          }
        };
    ownerClient.addListener(dispatchObserver);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              skewedOwner.authorizeWithOrigin(
                  source,
                  bound,
                  account,
                  issuer,
                  controlledCapacity,
                  OperationDeadline.start(skewedClock, callerDeadline),
                  origin))
          .isInstanceOf(IllegalStateException.class);
      // Lettuce wakes the caller just before it reports the command to listeners.
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() ->
              assertThat(dispatchResult)
                  .as("exact expired origin DISPATCH Redis result")
                  .hasValue(-1L));
    } finally {
      ownerClient.removeListener(dispatchObserver);
    }
    assertThat(evalshaCalls).as("origin DISPATCH is the only mutation; no INSTALL").hasValue(1);
    assertThat(admin.hget(ascii(origin.redisKey()), ascii("state"))).containsExactly(ascii("OPEN"));
    assertThat(admin.exists(ascii(capacityKey(assignment)))).isZero();
    var repository = new CanonicalGameplayCapacityOriginRepository(fixture.dsl());
    assertThat(repository.read(origin).state())
        .isEqualTo(CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest=?",
                    controlledCapacity.digest())
                .get(0, String.class))
        .isEqualTo("INSTALL_DISPATCHED");
  }

  @Test
  void originResolutionCannotClaimAfterPermitExpiresUnderCustodyLock() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var origin = prepareControlledOrigin(source);
    var before = CLOCK.instant();
    var clock = mock(Clock.class);
    var stepped = new AtomicBoolean();
    var permitExpiry = new AtomicReference<java.time.Instant>();
    when(clock.instant())
        .thenAnswer(ignored -> stepped.get() ? permitExpiry.get().plusMillis(1) : before);
    when(clock.millis()).thenAnswer(ignored -> clock.instant().toEpochMilli());
    var permitOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(), ownerClient, catalog, clock, tags);
    var permit =
        permitOwner.beginOriginObservation(origin.request(), before.plusSeconds(3).toEpochMilli());
    permitExpiry.set(permit.deadline());
    long callerDeadline = before.plusSeconds(5).toEpochMilli();
    assertThat(permit.deadline().plusMillis(1))
        .isBefore(java.time.Instant.ofEpochMilli(callerDeadline));
    var refusal =
        new AccountCapacityOriginResolution(
            origin.request(),
            AccountCapacityOriginResolution.Status.NO_ACCEPT_RETAINED,
            null,
            UUID.randomUUID());
    assertThat(before).isBefore(refusal.continuationPolicy().deadline());
    String imageQuery =
        "SELECT to_jsonb(o)::text, xmin::text FROM game_session_original_new_capacity_origin o"
            + " WHERE admission_attempt_id=?";
    UUID attempt = origin.request().admissionAttemptId();
    var original = fixture.dsl().fetchSingle(imageQuery, attempt);
    var afterLock =
        new DefaultExecuteListener() {
          @Override
          public void executeEnd(ExecuteContext context) {
            String statement = context.sql();
            if (statement != null
                && statement.contains("SELECT owner_instance_id,executor_fence FROM")
                && statement.contains("game_session_region_runtime_status")
                && statement.endsWith("FOR UPDATE")
                && stepped.compareAndSet(false, true)) {
              assertThat(clock.instant()).isAfter(permit.deadline());
            }
          }
        };
    var observed = DSL.using(fixture.dsl().configuration().deriveAppending(afterLock));
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            observed, ownerClient, catalog, clock, tags);
    assertThatThrownBy(() -> owner.receiveOriginResolution(refusal, permit, callerDeadline))
        .isInstanceOf(IllegalStateException.class);
    assertThat(stepped).isTrue();
    assertThat(fixture.dsl().fetchSingle(imageQuery, attempt)).isEqualTo(original);
    assertThat(admin.hget(ascii(origin.redisKey()), ascii("state"))).containsExactly(ascii("OPEN"));
    assertThat(fixture.dsl().fetchCount(DSL.table("game_session_original_new_capacity_execution")))
        .isZero();
  }

  @Test
  void retainedOpenOriginWithoutRedisMarkerIsRefusedAndNotRepaired() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    var origin =
        new CanonicalGameplayCapacityOrigin(
            controlledCapacity.request(),
            source.candidate(),
            assignment.tenantGameplayTag(),
            controlledCapacity.selectedOwnerId(),
            controlledCapacity.selectedOwnerFence());
    // Model a stop after the durable OPEN insert, before the inserting call submits INIT.
    var repository = new CanonicalGameplayCapacityOriginRepository(fixture.dsl());
    assertThat(repository.prepare(origin).insertedByThisCall()).isTrue();
    String imageQuery =
        "SELECT to_jsonb(o)::text,xmin::text,physical_marker_installed"
            + " FROM game_session_original_new_capacity_origin o WHERE admission_attempt_id=?";
    UUID attempt = origin.request().admissionAttemptId();
    var before = fixture.dsl().fetchSingle(imageQuery, attempt);
    assertThat(before.get("physical_marker_installed", Boolean.class)).isFalse();
    assertThat(admin.pttl(ascii(origin.redisKey()))).isEqualTo(-2L);
    // The controlled request has no Account-evaluated authority tuple, so it cannot pass through
    // prepareOrigin. This covers only the repeated SQL prepare and the exact Redis read.
    var retry = repository.prepare(origin);
    assertThat(retry.insertedByThisCall()).isFalse();
    assertThat(retry.retained().state()).isEqualTo(CanonicalGameplayCapacityOrigin.State.OPEN);
    var descriptor =
        catalog.require(CanonicalGameplayCapacityOriginCustodyRedisScriptContribution.SCRIPT_ID);
    byte[] script;
    try (var input = getClass().getClassLoader().getResourceAsStream(descriptor.resourcePath())) {
      assertThat(input).isNotNull();
      script = input.readAllBytes();
    }
    var redisOwner =
        new CanonicalGameplayCapacityOriginRedisOwner(
            () -> ownerClient.connect(ByteArrayCodec.INSTANCE),
            () -> TimeUnit.SECONDS.toMillis(5),
            close -> close.orTimeout(5, TimeUnit.SECONDS).join(),
            script,
            descriptor.sha256());
    assertThatThrownBy(() ->
            redisOwner.readExact(
                origin,
                retry.retained().ownerId(),
                retry.retained().ownerFence(),
                retry.retained().state()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact physical capacity origin custody unavailable");
    assertThat(fixture.dsl().fetchSingle(imageQuery, attempt)).isEqualTo(before);
    assertThat(admin.pttl(ascii(origin.redisKey()))).isEqualTo(-2L);
    assertThat(fixture.dsl().fetchCount(DSL.table("game_session_original_new_capacity_execution")))
        .isZero();
    // The same read succeeds once the marker exists, so only the missing marker was refused.
    redisOwner.apply(
        origin,
        CanonicalGameplayCapacityOriginRedisOwner.Action.INIT,
        origin.selectedOwnerId(),
        origin.selectedOwnerFence(),
        origin.selectedOwnerId(),
        origin.selectedOwnerFence(),
        CanonicalGameplayCapacityOrigin.State.OPEN,
        deadline());
    assertThat(
            redisOwner
                .readExact(
                    origin,
                    retry.retained().ownerId(),
                    retry.retained().ownerFence(),
                    retry.retained().state())
                .state())
        .isEqualTo(CanonicalGameplayCapacityOrigin.State.OPEN);
  }

  @Test
  void originRecoveryUsesTheTwoBackgroundSlotsAndTheFourOperationCeiling() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var origin = prepareControlledOrigin(source);
    var owner = capacityOwner();
    var permit = owner.beginOriginObservation(origin.request(), deadline());
    var refusal =
        new AccountCapacityOriginResolution(
            origin.request(),
            AccountCapacityOriginResolution.Status.NO_ACCEPT_RETAINED,
            null,
            UUID.randomUUID());
    String originImageQuery =
        "SELECT to_jsonb(o)::text,xmin::text FROM game_session_original_new_capacity_origin o"
            + " WHERE admission_attempt_id=?";
    UUID attempt = origin.request().admissionAttemptId();
    var beforeRefusedCalls = fixture.dsl().fetchSingle(originImageQuery, attempt);
    var backgroundEntered = new CountDownLatch(2);
    var foregroundEntered = new CountDownLatch(2);
    var release = new CompletableFuture<Void>();
    try (var callers = Executors.newFixedThreadPool(4)) {
      var holders = new ArrayList<SlotHolder>();
      try (AutoCloseable cleanup = () -> releaseSlotHolders(release, holders)) {
        holders.add(startSlotHolder(callers, backgroundEntered, release, true));
        holders.add(startSlotHolder(callers, backgroundEntered, release, true));
        assertThat(backgroundEntered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> owner.beginOriginObservation(origin.request(), deadline()))
            .isExactlyInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class)
            .hasMessage("Original NEW capacity execution budget is unavailable");
        assertThatThrownBy(() -> owner.receiveOriginResolution(refusal, permit, deadline()))
            .isExactlyInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class)
            .hasMessage("Original NEW capacity execution budget is unavailable");
        assertThat(fixture.dsl().fetchSingle(originImageQuery, attempt))
            .isEqualTo(beforeRefusedCalls);
        assertThat(admin.hget(ascii(origin.redisKey()), ascii("state")))
            .containsExactly(ascii("OPEN"));
        holders.add(startSlotHolder(callers, foregroundEntered, release));
        holders.add(startSlotHolder(callers, foregroundEntered, release));
        assertThat(foregroundEntered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() ->
                CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                    CLOCK, deadline(), budget -> true))
            .isInstanceOf(IllegalStateException.class);
        // Callback exit and physical permit release are awaited by cleanup, even if
        // its caller finished at the admitted deadline before the test released it.
      }
    }
    Clock afterPermit =
        Clock.offset(CLOCK, Duration.between(CLOCK.instant(), permit.deadline()).plusMillis(1));
    var resumedOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(), ownerClient, catalog, afterPermit, tags);
    long resumedDeadline = afterPermit.millis() + 10_000L;
    var nextPermit = resumedOwner.beginOriginObservation(origin.request(), resumedDeadline);
    assertThat(nextPermit.ordinal()).isEqualTo(permit.ordinal() + 1);
    resumedOwner.receiveOriginResolution(refusal, nextPermit, resumedDeadline);
    assertThat(admin.hget(ascii(origin.redisKey()), ascii("state")))
        .containsExactly(ascii("DENIED"));
  }

  @Test
  void installCannotCommitDispatchCustodyAfterPreparedOpenExpires() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    var reservationExpiry = controlledCapacity.reservation().expiresAt();
    var expiredOpenAt =
        java.time.Instant.ofEpochMilli(reservationExpiry.minusSeconds(1).toEpochMilli());
    var proofClock =
        java.time.Clock.fixed(expiredOpenAt.minusSeconds(60), java.time.ZoneOffset.UTC);
    var accountOpen = controlledAccountOpen(proofClock);
    var issuerOpen = issuerOpen();
    var beforeCommit = CLOCK.instant();
    assertThat(beforeCommit).isBefore(expiredOpenAt);
    var clock = mock(java.time.Clock.class);
    var stepped = new AtomicBoolean();
    when(clock.instant()).thenAnswer(ignored -> stepped.get() ? expiredOpenAt : beforeCommit);
    when(clock.millis()).thenAnswer(ignored -> clock.instant().toEpochMilli());
    var markerInserted = new AtomicBoolean();
    var afterInsert =
        new DefaultExecuteListener() {
          @Override
          public void executeEnd(ExecuteContext context) {
            String statement = context.sql();
            if (statement != null
                && statement.startsWith(
                    "INSERT INTO game_session_original_new_capacity_execution")) {
              markerInserted.set(true);
            }
          }
        };
    TransactionListener expireAtCommit =
        new TransactionListener() {
          @Override
          public void commitStart(TransactionContext context) {
            if (markerInserted.get()) {
              assertThat(clock.instant()).isBefore(expiredOpenAt);
              assertThat(expiredOpenAt)
                  .as("the reservation remains live at the injected OPEN expiry")
                  .isBefore(reservationExpiry);
              stepped.set(true);
            }
          }
        };
    var observed =
        DSL.using(
            fixture
                .dsl()
                .configuration()
                .deriveAppending(afterInsert)
                .deriveAppending(expireAtCommit));
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            observed, ownerClient, catalog, clock, tags);
    String capacityKey = capacityKey(tags.assignmentForTransition(fixture.transitionId()));
    var operation = OperationDeadline.start(clock, Long.MAX_VALUE);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              owner.authorize(
                  source, bound, accountOpen, issuerOpen, controlledCapacity, operation))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasRootCauseMessage("Original NEW final admission Redis readback is unavailable");
    }
    assertThat(markerInserted).isTrue();
    assertThat(stepped).isTrue();
    assertThat(operation.isExpired()).isFalse();
    assertThat(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT 1 FROM game_session_original_new_capacity_execution WHERE execution_digest=?",
                    controlledCapacity.digest()))
        .isNull();
    assertThat(admin.type(ascii(capacityKey))).isEqualTo("none");
  }

  @Test
  void lostDispatchCommitReplyBeforeRedisSendRetainsIndeterminateOriginal() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    var settings = databaseSettings();
    DriverManagerDataSource raw = new DriverManagerDataSource();
    raw.setDriverClassName("org.postgresql.Driver");
    raw.setUrl(settings.url());
    raw.setUsername(settings.username());
    raw.setPassword(settings.password());
    var stoppedAfterCommit = new java.util.concurrent.atomic.AtomicBoolean();
    var stoppingDataSource =
        new org.springframework.jdbc.datasource.DelegatingDataSource(raw) {
          @Override
          public java.sql.Connection getConnection() throws java.sql.SQLException {
            return failDispatchCommitReplyAfterMarker(
                super.getConnection(), raw, controlledCapacity.digest(), stoppedAfterCommit);
          }
        };
    var stoppingDsl = org.jooq.impl.DSL.using(stoppingDataSource, org.jooq.SQLDialect.POSTGRES);
    var stoppingOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            stoppingDsl, ownerClient, catalog, CLOCK, tags);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var physicalBefore = physicalImage();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var rawTemplate = credential.template();
        var template = rawTemplate.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              stoppingOwner.authorize(
                  source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isInstanceOf(RuntimeException.class);
      assertThat(stoppedAfterCommit).isTrue();
      String retainedAfterCommitLoss = sqlImage();
      String originalKey = capacityKey(tags.assignmentForTransition(fixture.transitionId()));
      assertThat(admin.type(ascii(originalKey))).isEqualTo("none");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE execution_digest=?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("INSTALL_DISPATCHED");
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(
                      source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .isNotInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class)
          .hasMessage("Original NEW capacity execution is indeterminate");
      assertThat(sqlImage()).isEqualTo(retainedAfterCommitLoss);
      assertThat(admin.type(ascii(originalKey))).isEqualTo("none");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE execution_digest=?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("INSTALL_DISPATCHED");
    }
    String retained = sqlImage();
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(retained);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(physicalImage()).isEqualTo(physicalBefore);
  }

  @Test
  void ownerMovementBeforeCapacityAuthorizationRefusesOriginalDispatchWithoutMutation()
      throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var binding = source.candidate().bindingIdentity();
    assertThat(
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_region_runtime_status SET executor_fence = executor_fence + 1 WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                    binding.tenantId(),
                    binding.gameInstanceId(),
                    binding.regionId()))
        .isEqualTo(1);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    String rows = sqlImage();
    var physical = physicalImage();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var bound = raw.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(source, bound, account, issuer, controlledCapacity, deadline()))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity execution is indeterminate")
          .hasStackTraceContaining(
              CanonicalGameplayOriginalNewCapacityExecutionOwner.class.getName()
                  + ".requireSelectedOwner");
    }
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
  }
}
