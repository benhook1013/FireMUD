package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.KillArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.codec.ByteArrayCodec;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanonicalGameplayRegionTransferSerializationIntegrationTest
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

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ownerInstallUsesFreshReadCommittedSnapshotAfterWaitingForAdvisoryLock(
      boolean dispatchWhileWaiting) throws Exception {
    try (var proof = new TransferSqlProof();
        var dispatchSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        var blocker =
            java.sql.DriverManager.getConnection(
                rawWorkerUrl(),
                postgresContainer().getUsername(),
                postgresContainer().getPassword())) {
      var dispatched = proof.newIndependentControlledOriginExecution();
      if (dispatchWhileWaiting) {
        proof.precharge(dispatched);
        proof.authorizeAccountSend(dispatched);
      }
      String tag =
          CanonicalGameplayRegionRedisKeys.tenantRegionTag(
              proof.scope.tenantId(), proof.scope.gameInstanceId(), proof.scope.regionId());
      blocker.setAutoCommit(false);
      try (var lock =
          blocker.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
        lock.setString(1, "game-session-region-owner-install:v1:" + tag);
        lock.execute();
      }
      int blockerPid;
      try (var statement = blocker.createStatement();
          var result = statement.executeQuery("SELECT pg_backend_pid()")) {
        assertThat(result.next()).isTrue();
        blockerPid = result.getInt(1);
      }

      var repeatableReadSource =
          new DriverManagerDataSource() {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
              java.sql.Connection connection = super.getConnection();
              connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
              return connection;
            }
          };
      repeatableReadSource.setDriverClassName(postgresContainer().getDriverClassName());
      String url = postgresContainer().getJdbcUrl();
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      repeatableReadSource.setUrl(
          url
              + (url.contains("?") ? "&" : "?")
              + "currentSchema="
              + schema
              + "&connectTimeout=3&socketTimeout=5");
      repeatableReadSource.setUsername(postgresContainer().getUsername());
      repeatableReadSource.setPassword(postgresContainer().getPassword());
      AtomicInteger installIsolation = new AtomicInteger(-1);
      AtomicInteger custodyReads = new AtomicInteger();
      var installObserver =
          new ExecuteListener() {
            @Override
            public void executeStart(ExecuteContext context) {
              String query = context.sql();
              if (query != null
                  && query.contains("game_session_original_new_capacity_execution")
                  && query.contains("game_session_canonical_binding_region_bridge_obligation")) {
                custodyReads.incrementAndGet();
              }
              if (!"SELECT pg_advisory_xact_lock(hashtextextended(?, 0))".equals(query)) {
                return;
              }
              var statement = context.statement();
              if (statement == null) {
                throw new AssertionError(
                    "Install transaction did not prepare the advisory-lock statement");
              }
              try {
                installIsolation.set(statement.getConnection().getTransactionIsolation());
              } catch (SQLException failure) {
                throw new AssertionError(
                    "Could not read the install transaction isolation", failure);
              }
            }
          };
      DSLContext repeatableReadDsl = DSL.using(repeatableReadSource, SQLDialect.POSTGRES);
      var repeatableReadRepository =
          new CanonicalGameplayRegionRuntimeStatusRepository(
              DSL.using(
                  repeatableReadDsl
                      .configuration()
                      .derive(new DefaultExecuteListenerProvider(installObserver))));
      assertThat(repeatableReadRepository.find(proof.scope)).contains(proof.prior);
      Future<?> install =
          executor.submit(() ->
              repeatableReadRepository.installOwner(
                  proof.scope,
                  1L,
                  proof.prior,
                  "e".repeat(64),
                  "game-session-service",
                  "repeatable-read-successor",
                  Instant.parse("2026-10-26T00:00:03Z"),
                  null,
                  repeatableReadRepository.findTimelinePreparation(proof.scope).orElseThrow(),
                  null));

      try {
        assertDatabaseWaitsFor(proof.sql, blockerPid);
        assertThat(installIsolation.get()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
        assertThat(custodyReads.get()).isZero();
        if (dispatchWhileWaiting) {
          // Keep this write independent of the blocked installer and bound JDBC I/O before
          // releasing the blocker. The fixture datasource uses separate autocommit connections.
          proof.insertExecution(
              DSL.using(dispatchSource, SQLDialect.POSTGRES),
              dispatched,
              "INSTALL_DISPATCHED",
              null);
        }
      } finally {
        blocker.commit();
      }

      if (dispatchWhileWaiting) {
        assertThatThrownBy(() -> install.get(10, TimeUnit.SECONDS))
            .rootCause()
            .isInstanceOfSatisfying(
                IllegalStateException.class,
                failure ->
                    assertThat(failure)
                        .hasMessage("Canonical Game Session region ownership is unavailable"));
        assertThat(proof.currentOwner()).isEqualTo(proof.prior);
        assertThat(proof.executionState(dispatched)).isEqualTo("INSTALL_DISPATCHED");
      } else {
        install.get(10, TimeUnit.SECONDS);
        var successor = proof.currentOwner();
        assertThat(successor.ownerInstanceId()).isEqualTo("repeatable-read-successor");
        assertThat(successor.executorFence()).isGreaterThan(proof.prior.executorFence());
        assertThat(proof.executionState(dispatched)).isNull();
      }
      assertThat(custodyReads.get()).isPositive();

      var current = proof.currentOwner();
      installIsolation.set(-1);
      assertThatThrownBy(() ->
              repeatableReadRepository.installOwner(
                  proof.scope,
                  current.regionEpoch(),
                  null,
                  "f".repeat(64),
                  current.ownerService(),
                  "replacement-without-original-owner-evidence",
                  proof.clock.instant()))
          .rootCause()
          .isInstanceOf(
              CanonicalGameplayRegionRuntimeStatusRepository.ExistingOwnerReplacementRefused.class);
      assertThat(installIsolation.get()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
      assertThat(proof.currentOwner()).isEqualTo(current);
    }
  }

  @Test
  void accountAbortWaitsUntilTheSelectedOwnerSettlesTheExactDenial() throws Exception {
    try (var proof = new TransferSqlProof(1, 1_048_576L, 3)) {
      var original = proof.execution;
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              original.selectedOwnerId(), original.selectedOwnerFence());
      var denial = new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID());
      proof.authorizeAccountSend(original);
      assertThat(proof.executionState(original)).isNull();
      // The PROVISIONAL source is the only one that can settle the denial, so abort waits for it.
      assertThatThrownBy(() -> proof.fixture.recordOriginalAccountAbort())
          .hasMessageContaining("waits for its undispatched capacity charge to settle");

      proof
          .capacity(proof.sql)
          .settleDeniedCharge(
              proof.admission, original.request(), selected, denial, transferDeadline());
      assertThat(proof.fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
      CanonicalGameplayBindingInventoryRepository.requireSettledCapacityCharges(
          proof.sql, original.transitionId());
      // A previously aborted original refuses assignment before charge preparation. The
      // concurrent-abort case below exercises the later locked PROVISIONAL gate separately.
      var afterAbort = proof.newControlledExecution();
      assertThatThrownBy(() -> proof.precharge(afterAbort))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessageContaining(
              "The persisted transition and candidate inventory do not form one exact target");
      assertThat(
              proof.sql.fetchCount(
                  org.jooq.impl.DSL.table("game_session_capacity_evidence_charge"),
                  org.jooq
                      .impl
                      .DSL
                      .field("admission_attempt_id")
                      .eq(afterAbort.request().admissionAttemptId())))
          .isZero();

      String chargeSql =
          "SELECT account_denial_id,account_denial_kind FROM game_session_capacity_evidence_charge"
              + " WHERE admission_attempt_id=?";
      var charge = proof.sql.fetchSingle(chargeSql, original.request().admissionAttemptId());
      assertThat(charge.get("account_denial_id", UUID.class)).isEqualTo(denial.durableDenialId());
      assertThat(charge.get("account_denial_kind", String.class)).isEqualTo(denial.code().name());
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge"
                          + " WHERE tenant_id=? AND account_denial_id IS NULL",
                      original.request().identity().tenantId())
                  .get(0, Long.class))
          .isZero();
      assertThat(proof.executionState(original)).isNull();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void prechargeRefusesWhenDefinitiveAbortWinsWhileRegionRowIsLocked() throws Exception {
    try (var proof = new TransferSqlProof();
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      String seed = "capacity-abort-race-" + UUID.randomUUID();
      var late = proof.newIndependentControlledOriginExecution(seed);
      Future<Throwable> charge =
          executor.submit(() -> {
            try {
              proof
                  .capacity(gate.attach(proof.sql))
                  .precharge(
                      proof.sourceFor(late),
                      late.request(),
                      new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                          late.selectedOwnerId(), late.selectedOwnerFence()),
                      transferDeadline());
              return null;
            } catch (Throwable refusal) {
              return refusal;
            }
          });
      try {
        gate.awaitLock();
        assertThat(proof.fixture.recordOtherAccountAbort(seed).isAccountAborted()).isTrue();
        assertThat(charge.isDone()).isFalse();
      } finally {
        gate.release();
      }

      Throwable refusal = charge.get(10, TimeUnit.SECONDS);
      assertThat(refusal).isInstanceOf(RuntimeException.class);
      assertThat(refusal.getStackTrace())
          .anyMatch(frame ->
              frame.getClassName().endsWith("CanonicalGameplayOriginalNewCapacityExecutionOwner")
                  && frame.getMethodName().equals("requireProvisionalTransitionForCapacity"));
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                  late.request().admissionAttemptId()))
          .isNull();
    }
  }

  @Test
  void actualAuthorizationHoldingRegionRowMakesFreezeWaitAndRetainsThatOriginal() throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution);
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      Future<?> authorization =
          executor.submit(() ->
              proof
                  .capacity(gate.attach(proof.sql))
                  .authorize(
                      proof.admission,
                      template,
                      account,
                      issuer,
                      proof.execution,
                      transferDeadline()));
      gate.awaitLock();
      Future<UUID> freeze =
          executor.submit(() ->
              proof.transfers.within(
                  transferDeadline(), ignored -> proof.transfers.begin(proof.scope, proof.prior)));
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(freeze.isDone()).isFalse();
      } finally {
        gate.release();
      }
      authorization.get(10, TimeUnit.SECONDS);
      UUID id = freeze.get(10, TimeUnit.SECONDS);
      assertThat(id).isNotNull();
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> captured =
          proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id));
      assertThat(captured)
          .extracting(item -> item.execution().digest())
          .containsExactly(proof.execution.digest());
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void denialSettlementRequiresTheCurrentSelectedOwner(boolean ownerReplaced) throws Exception {
    try (var proof = new TransferSqlProof()) {
      var original = proof.execution;
      proof.authorizeAccountSend(original);
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              original.selectedOwnerId(), original.selectedOwnerFence());
      var denial = new Refusal(Failure.CAPACITY_EVALUATION_EXPIRED, UUID.randomUUID());
      Runnable settle =
          () ->
              proof
                  .capacity(proof.sql)
                  .settleDeniedCharge(
                      proof.admission, original.request(), selected, denial, transferDeadline());
      if (ownerReplaced) {
        // Only settled custody can yield ownership. Its original owner cannot settle again
        // after the exact successor takes the fence.
        settle.run();
        proof.rawReplaceOwner("denial-settlement-successor", "e".repeat(64));
        String retainedQuery =
            """
            SELECT to_jsonb(c)::text AS charge,
                coalesce((SELECT to_jsonb(e)::text
                  FROM game_session_original_new_capacity_execution e
                  WHERE e.admission_attempt_id = c.admission_attempt_id), '<absent>') AS execution
            FROM game_session_capacity_evidence_charge c
            WHERE c.admission_attempt_id = ?
            """;
        var attemptId = original.request().admissionAttemptId();
        var retainedBefore = proof.sql.fetchSingle(retainedQuery, attemptId).intoMap();
        assertThatThrownBy(settle::run)
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW capacity execution is indeterminate")
            .hasStackTraceContaining(
                "CanonicalGameplayOriginalNewCapacityExecutionOwner.requireSelectedOwner");
        var retainedAfter = proof.sql.fetchSingle(retainedQuery, attemptId).intoMap();
        assertThat(retainedAfter).isEqualTo(retainedBefore);
      } else {
        settle.run();
        settle.run();
        var restarted = proof.capacity(proof.sql);
        assertThat(
                restarted
                    .findExistingCharge(
                        proof.admission, original.request(), selected, transferDeadline())
                    .accountDenial())
            .isEqualTo(denial);
        var wrongKind = new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denial.durableDenialId());
        assertThatThrownBy(() ->
                restarted.settleDeniedCharge(
                    proof.admission, original.request(), selected, wrongKind, transferDeadline()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW capacity evidence budget is unavailable");
      }
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_denial_id FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      original.request().admissionAttemptId())
                  .get(0, UUID.class))
          .isEqualTo(denial.durableDenialId());
    }
  }

  @Test
  void capacityChargeRequiresTheTransitionRequestIdentity() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var mismatched = proof.newMismatchedRequestExecution();
      var request = mismatched.request();
      var identity = request.identity();
      assertThat(identity.requestId())
          .isNotEqualTo(proof.execution.request().identity().requestId());

      assertThatThrownBy(() ->
              proof.sql.transaction(configuration ->
                  DSL.using(configuration)
                      .execute(
                          "INSERT INTO game_session_capacity_evidence_charge"
                              + " (admission_attempt_id,tenant_id,request_id,admission_id,"
                              + "capacity_rearm_fence,mutation_digest,candidate_digest,"
                              + "selected_owner_id,selected_owner_fence,reserved_binding_bytes,"
                              + "account_send_state,account_send_evidence_expires_at)"
                              + " VALUES (?,?,?,?,?,?,?,?,?,1048576,'UNCLAIMED',CAST(? AS timestamptz))",
                          request.admissionAttemptId(),
                          identity.tenantId(),
                          identity.requestId(),
                          identity.admissionId(),
                          request.capacityRearmFence(),
                          request.mutationDigest(),
                          mismatched.candidateDigest(),
                          mismatched.selectedOwnerId(),
                          mismatched.selectedOwnerFence(),
                          java.time.OffsetDateTime.ofInstant(
                              request
                                  .evidence()
                                  .expiresAt()
                                  .truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                              java.time.ZoneOffset.UTC))))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Capacity evidence source is unavailable");
              });

      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT request_id FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      proof.execution.request().admissionAttemptId())
                  .get(0, UUID.class))
          .isEqualTo(proof.execution.request().identity().requestId());

      var exact = proof.newIndependentControlledOriginExecution();
      proof.precharge(exact);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT request_id,admission_id,candidate_digest"
                          + " FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      exact.request().admissionAttemptId())
                  .intoMap())
          .containsEntry("request_id", exact.request().identity().requestId())
          .containsEntry("admission_id", exact.request().identity().admissionId())
          .containsEntry("candidate_digest", exact.candidateDigest());
    }
  }

  @Test
  void transferItemRequiresExactAllocationVersionAndWorkloadNamespace() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transferId = proof.insertRawFrozenTransfer(proof.sql);
      var assignment = proof.tags.assignmentForTransition(proof.execution.transitionId());
      String insert =
          "INSERT INTO game_session_region_owner_transfer_item"
              + " (transfer_id,target_ordinal,execution_digest,canonical_execution,candidate_digest,"
              + "tenant_gameplay_tag,workload_namespace,allocation_version)"
              + " VALUES (?,?,?,?,?,?,?,?)";

      assertThatThrownBy(() ->
              proof.sql.transaction(configuration ->
                  DSL.using(configuration)
                      .execute(
                          insert,
                          transferId,
                          0L,
                          proof.execution.digest(),
                          proof.execution.canonicalBytes(),
                          proof.execution.candidateDigest(),
                          assignment.tenantGameplayTag(),
                          assignment.workloadNamespace(),
                          assignment.allocationVersion() + 1)))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Transfer item differs from unresolved original region execution");
              });
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                  transferId))
          .isNull();

      assertThatThrownBy(() ->
              proof.sql.transaction(configuration ->
                  DSL.using(configuration)
                      .execute(
                          insert,
                          transferId,
                          0L,
                          proof.execution.digest(),
                          proof.execution.canonicalBytes(),
                          proof.execution.candidateDigest(),
                          assignment.tenantGameplayTag(),
                          "wrong-workload-namespace",
                          assignment.allocationVersion())))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Transfer item differs from unresolved original region execution");
              });
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                  transferId))
          .isNull();

      proof.insertRawTransferItem(proof.sql, transferId, 0);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT workload_namespace,allocation_version"
                          + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                      transferId)
                  .intoMap())
          .containsEntry("workload_namespace", assignment.workloadNamespace())
          .containsEntry("allocation_version", assignment.allocationVersion());
    }
  }

  @Test
  void expiredFreshEvidenceCannotChargeButExactRetainedDenialStillReplays() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var original = proof.execution;
      var fresh = proof.newIndependentControlledOriginExecution();
      var denial = UUID.randomUUID();
      proof.settle(original, denial);
      var tag = proof.tags.assignmentForTransition(original.transitionId()).tenantGameplayTag();
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              original.selectedOwnerId(), original.selectedOwnerFence());
      java.util.function.BiFunction<
              OriginalNewCapacityExecution,
              Clock,
              CanonicalGameplayCapacityEvidenceBudget.RetainedCharge>
          precharge =
              (execution, clock) ->
                  proof.sql.transactionResult(configuration ->
                      CanonicalGameplayCapacityEvidenceBudget.precharge(
                          DSL.using(configuration),
                          execution.request(),
                          execution.candidateDigest(),
                          selected,
                          tag,
                          clock));
      var expiresAt = fresh.request().evidence().expiresAt();
      String chargeLookup =
          "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      assertThatThrownBy(
              () -> precharge.apply(fresh, Clock.fixed(expiresAt, java.time.ZoneOffset.UTC)))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");
      assertThat(proof.sql.fetchOne(chargeLookup, fresh.request().admissionAttemptId())).isNull();

      assertThat(
              precharge.apply(
                  fresh, Clock.fixed(expiresAt.minusMillis(1), java.time.ZoneOffset.UTC)))
          .isNull();
      assertThat(proof.sql.fetchOne(chargeLookup, fresh.request().admissionAttemptId()))
          .isNotNull();

      assertThat(
              precharge
                  .apply(
                      original,
                      Clock.fixed(
                          original.request().evidence().expiresAt(), java.time.ZoneOffset.UTC))
                  .accountDenial())
          .isEqualTo(new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denial));
    }
  }

  @Test
  void settlementWaitsForUncommittedDispatchAndPreservesItsActiveCharge() throws Exception {
    try (var proof = new TransferSqlProof(1, 1_048_576L, 3);
        var workerDataSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      DSLContext workerSql = DSL.using(workerDataSource, SQLDialect.POSTGRES);
      var original = proof.execution;
      proof.authorizeAccountSend(original);
      var denial = new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID());
      var tag = proof.tags.assignmentForTransition(original.transitionId()).tenantGameplayTag();
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              original.selectedOwnerId(), original.selectedOwnerFence());
      var dispatched = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var blockerPid = new AtomicInteger();
      Future<?> dispatch =
          executor.submit(() ->
              workerSql.transaction(configuration -> {
                DSLContext transaction = DSL.using(configuration);
                transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                proof.insertExecution(transaction, original, "INSTALL_DISPATCHED", null);
                blockerPid.set(
                    transaction.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class));
                dispatched.countDown();
                try {
                  if (!release.await(5, TimeUnit.SECONDS))
                    throw new AssertionError("Dispatch transaction gate was not released");
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(interrupted);
                }
              }));
      try {
        awaitGate(dispatched, dispatch, "Dispatch did not reach its transaction gate");
        Future<?> settlement =
            executor.submit(() ->
                assertThatThrownBy(() ->
                        workerSql.transaction(configuration -> {
                          var transaction = DSL.using(configuration);
                          transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                          CanonicalGameplayCapacityEvidenceBudget.settleDenied(
                              transaction,
                              original.request(),
                              original.candidateDigest(),
                              selected,
                              tag,
                              denial);
                        }))
                    .isInstanceOf(org.jooq.exception.DataAccessException.class)
                    .hasMessageContaining(
                        "Execution custody prevents capacity evidence charge changes"));
        assertDatabaseWaitsFor(proof.sql, blockerPid.get());
        assertThat(settlement.isDone()).isFalse();
        release.countDown();
        dispatch.get(10, TimeUnit.SECONDS);
        settlement.get(10, TimeUnit.SECONDS);
        assertThat(proof.executionState(original)).isEqualTo("INSTALL_DISPATCHED");
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT account_send_state, account_denial_id, account_unsent_released_at"
                            + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                        original.request().admissionAttemptId())
                    .intoMap())
            .containsEntry("account_send_state", "MAY_HAVE_SENT")
            .containsEntry("account_denial_id", null)
            .containsEntry("account_unsent_released_at", null);
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void actualFreezeUsesReadCommittedWithRepeatableReadDatasourceAfterAuthorizationWaits()
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution);
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        var repeatableReadSource = boundedWorkerDataSource(proof)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      Future<?> authorization =
          executor.submit(() ->
              proof
                  .capacity(gate.attach(proof.sql))
                  .authorize(
                      proof.admission,
                      template,
                      account,
                      issuer,
                      proof.execution,
                      transferDeadline()));
      gate.awaitLock();

      repeatableReadSource.setTransactionIsolation("TRANSACTION_REPEATABLE_READ");
      var repeatableReadTransfers =
          new CanonicalGameplayRegionOwnerTransferRepository(
              DSL.using(repeatableReadSource, SQLDialect.POSTGRES), proof.clock, proof.tags);
      Future<UUID> freeze =
          executor.submit(() ->
              repeatableReadTransfers.within(
                  transferDeadline(),
                  ignored -> repeatableReadTransfers.begin(proof.scope, proof.prior)));
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(freeze.isDone()).isFalse();
      } finally {
        gate.release();
      }

      authorization.get(10, TimeUnit.SECONDS);
      UUID transferId = freeze.get(10, TimeUnit.SECONDS);
      assertThat(transferId).isNotNull();
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("FROZEN");
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> captured =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(transferId));
      assertThat(captured)
          .extracting(item -> item.execution().digest())
          .containsExactly(proof.execution.digest());
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void freezeHoldingRegionRowMakesALateChargeWaitThenRefuse() throws Exception {
    try (var proof = new TransferSqlProof();
        var workerDataSource = boundedWorkerDataSource(proof);
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      // The original charge is dispatched first, so the freeze may proceed.
      proof.seedUndeliveredDispatch(proof.execution);
      var late = proof.newIndependentControlledOriginExecution();
      DSLContext workerSql = DSL.using(workerDataSource, SQLDialect.POSTGRES);
      Future<UUID> freeze =
          executor.submit(() ->
              gate.attach(workerSql)
                  .transactionResult(configuration -> {
                    DSLContext transaction = DSL.using(configuration);
                    transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                    transaction.fetchSingle(
                        "SELECT 1 FROM game_session_region_runtime_status"
                            + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?"
                            + " FOR UPDATE",
                        proof.scope.tenantId(),
                        proof.scope.gameInstanceId(),
                        proof.scope.regionId());
                    return proof.insertRawFrozenTransfer(transaction);
                  }));
      gate.awaitLock();
      Future<?> refused =
          executor.submit(() -> {
            assertThatThrownBy(() -> proof.precharge(late))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining(
                    "CanonicalGameplayOriginalNewCapacityExecutionOwner.requireSelectedOwner");
          });
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(refused.isDone()).isFalse();
      } finally {
        gate.release();
      }
      UUID id = freeze.get(10, TimeUnit.SECONDS);
      refused.get(10, TimeUnit.SECONDS);
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                  late.request().admissionAttemptId()))
          .isNull();
      proof.insertRawTransferItem(proof.sql, id, 0);
      assertThat(proof.transferExecutionDigests(id)).containsExactly(proof.execution.digest());
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void freezeWaitsForAConcurrentPrechargeThenRefusesItsUndispatchedCharge() throws Exception {
    try (var proof = new TransferSqlProof();
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      proof.seedUndeliveredDispatch(proof.execution);
      var late = proof.newIndependentControlledOriginExecution();
      Future<?> charge =
          executor.submit(() ->
              proof
                  .capacity(gate.attach(proof.sql))
                  .precharge(
                      proof.sourceFor(late),
                      late.request(),
                      new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                          late.selectedOwnerId(), late.selectedOwnerFence()),
                      transferDeadline()));
      gate.awaitLock();
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      Future<?> freeze =
          executor.submit(() -> {
            try (var connection =
                java.sql.DriverManager.getConnection(
                    rawWorkerUrl(),
                    postgresContainer().getUsername(),
                    postgresContainer().getPassword())) {
              connection.setSchema(schema);
              connection.setAutoCommit(false);
              DSLContext rawSql = DSL.using(connection, SQLDialect.POSTGRES);
              rawSql.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
              assertThatThrownBy(() -> proof.insertRawFrozenTransfer(rawSql))
                  .hasMessageContaining(
                      "Undispatched capacity charge blocks region transfer freeze");
              connection.rollback();
            }
            return null;
          });
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(freeze.isDone()).isFalse();
      } finally {
        gate.release();
      }
      charge.get(10, TimeUnit.SECONDS);
      freeze.get(10, TimeUnit.SECONDS);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_region_owner_transfer"
                          + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                      proof.scope.tenantId(),
                      proof.scope.gameInstanceId(),
                      proof.scope.regionId())
                  .get(0, Long.class))
          .isZero();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void rawFrozenTransferInsertWaitsForAuthorizationAndRetainsIt() throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution);
        var gate = new RegionRowLockGate();
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      Future<?> authorization =
          executor.submit(() ->
              proof
                  .capacity(gate.attach(proof.sql))
                  .authorize(
                      proof.admission,
                      template,
                      account,
                      issuer,
                      proof.execution,
                      transferDeadline()));
      gate.awaitLock();
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      Future<UUID> freeze =
          executor.submit(() -> {
            try (var connection =
                java.sql.DriverManager.getConnection(
                    rawWorkerUrl(),
                    postgresContainer().getUsername(),
                    postgresContainer().getPassword())) {
              connection.setSchema(schema);
              connection.setAutoCommit(false);
              DSLContext rawSql = DSL.using(connection, SQLDialect.POSTGRES);
              rawSql.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
              UUID transferId = proof.insertRawFrozenTransfer(rawSql);
              connection.commit();
              return transferId;
            }
          });
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(freeze.isDone()).isFalse();
      } finally {
        gate.release();
      }
      authorization.get(10, TimeUnit.SECONDS);
      UUID transferId = freeze.get(10, TimeUnit.SECONDS);
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");
      var captured =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(transferId));
      assertThat(captured)
          .extracting(item -> item.execution().digest())
          .containsExactly(proof.execution.digest());
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void rawFrozenInsertAndCapacityDispatchRejectRepeatableRead() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.authorizeAccountSend(proof.execution);
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                DSLContext tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                proof.insertRawFrozenTransfer(tx);
              }))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Region transfer freeze requires READ COMMITTED owner fencing");
              });
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                DSLContext tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                proof.insertExecution(tx, proof.execution, "INSTALL_DISPATCHED", null);
              }))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage()).contains("requires READ COMMITTED");
              });
      assertThat(proof.executionState(proof.execution)).isNull();
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                  .get(0, Long.class))
          .isZero();
    }
  }

  @Test
  void rawOwnerReplacementRejectsSnapshotThatPredatesCommittedDispatch() throws Exception {
    try (var proof = new TransferSqlProof()) {
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      try (var connection =
          java.sql.DriverManager.getConnection(
              rawWorkerUrl(),
              postgresContainer().getUsername(),
              postgresContainer().getPassword())) {
        connection.setSchema(schema);
        connection.setAutoCommit(false);
        DSLContext tx = DSL.using(connection, SQLDialect.POSTGRES);
        tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
        assertThat(
                tx.fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                    .get(0, Long.class))
            .isZero();

        proof.seedUndeliveredDispatch(proof.execution);
        assertThat(proof.executionState(proof.execution)).isEqualTo("INSTALL_DISPATCHED");
        assertThatThrownBy(
                () -> proof.rawReplaceOwner(tx, "stale-snapshot-successor", "e".repeat(64)))
            .rootCause()
            .isInstanceOfSatisfying(
                org.postgresql.util.PSQLException.class,
                failure -> {
                  assertThat(failure.getSQLState()).isEqualTo("23514");
                  assertThat(failure.getMessage())
                      .contains("Region owner replacement requires READ COMMITTED owner fencing");
                });
        connection.rollback();
      }
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.executionState(proof.execution)).isEqualTo("INSTALL_DISPATCHED");
    }
  }

  @Test
  void staleTransferEnrollmentAfterTerminalCloseIsRefusedAndFrozenIntentCanResume()
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      UUID transferId = proof.begin();
      assertThat(
              proof.sql.fetch(
                  "SELECT execution_digest FROM game_session_original_new_capacity_execution"
                      + " WHERE execution_digest=? AND status='AUTHORIZED'",
                  proof.execution.digest()))
          .hasSize(1);
      // Freeze/census selected this exact assignment before the terminal close below. Reuse the
      // captured value for the stale insert so the test reaches the SQL custody guard rather than
      // trying to rediscover an inventory that has since become terminal.
      var capturedAssignment = proof.tags.assignmentForTransition(proof.execution.transitionId());

      // Retain a real terminal result through the owner fixture after the transfer's pending
      // census selected this execution but before that stale selection inserts its child row.
      assertThat(proof.fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
      proof
          .capacity(proof.sql)
          .closeOriginalAttempt(proof.execution.request(), proof.execution.reservation());
      var terminal =
          proof.sql.fetchSingle(
              "SELECT status,terminal_readback FROM game_session_original_new_capacity_execution"
                  + " WHERE execution_digest=?",
              proof.execution.digest());
      assertThat(terminal.get("status", String.class)).isEqualTo("CLOSED");
      assertThat(terminal.get("terminal_readback", byte[].class)).isNotEmpty();
      assertThat(
              proof
                  .capacity(proof.sql)
                  .readExact(proof.execution.request(), proof.execution.reservation())
                  .disposition())
          .isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");

      assertThatThrownBy(
              () -> proof.insertRawTransferItem(proof.sql, transferId, 0, capturedAssignment))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Transfer item differs from unresolved original region execution");
              });
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                  transferId))
          .isNull();
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("FROZEN");

      var frozen =
          proof.coordinator.frozenOriginal(proof.execution.transitionId(), transferDeadline());
      assertThat(frozen).isNotNull();
      assertThat(frozen.transferId()).isEqualTo(transferId);
      assertThat(
              proof.coordinator.resumeWithSuccessorGrant(
                  frozen,
                  proof.scope,
                  proof.prior,
                  transferDeadline(),
                  null,
                  budget -> budget.check()))
          .isEqualTo(transferId);
      var installed = proof.install(transferId);
      assertThat(installed.ownerInstanceId()).isEqualTo("sql-proof-successor");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("COMPLETED");
      assertThat(proof.executionState(proof.execution)).isEqualTo("CLOSED");
      assertThat(
              proof.sql.fetchCount(
                  org.jooq.impl.DSL.table("game_session_region_owner_transfer_item")))
          .isZero();
    }
  }

  @Test
  void ownerReplacementGuardTracksAuthorizedThenExactlyClosedCapacityExecution() throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");

      assertOwnerReplacementGuard(proof, "owner-successor-while-authorized", false);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");

      assertThat(proof.fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
      proof
          .capacity(proof.sql)
          .closeOriginalAttempt(proof.execution.request(), proof.execution.reservation());
      var terminal =
          proof.sql.fetchSingle(
              "SELECT status,terminal_readback FROM game_session_original_new_capacity_execution"
                  + " WHERE execution_digest=?",
              proof.execution.digest());
      assertThat(terminal.get("status", String.class)).isEqualTo("CLOSED");
      assertThat(terminal.get("terminal_readback", byte[].class)).isNotEmpty();
      assertThat(
              proof
                  .capacity(proof.sql)
                  .readExact(proof.execution.request(), proof.execution.reservation())
                  .disposition())
          .isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");

      assertOwnerReplacementGuard(proof, "owner-successor-after-closed-retention", true);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.executionState(proof.execution)).isEqualTo("CLOSED");
    }
  }

  private void assertOwnerReplacementGuard(
      TransferSqlProof proof, String successor, boolean expectedSuccess) throws Exception {
    String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
    try (var connection =
        java.sql.DriverManager.getConnection(
            rawWorkerUrl(), postgresContainer().getUsername(), postgresContainer().getPassword())) {
      connection.setSchema(schema);
      connection.setAutoCommit(false);
      DSLContext tx = DSL.using(connection, SQLDialect.POSTGRES);
      tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
      tx.execute("SAVEPOINT guarded_owner_replacement");
      if (expectedSuccess) {
        assertThat(replaceOwner(tx, proof, successor)).isEqualTo(1);
      } else {
        assertThatThrownBy(() -> replaceOwner(tx, proof, successor))
            .rootCause()
            .isInstanceOfSatisfying(
                org.postgresql.util.PSQLException.class,
                failure -> {
                  assertThat(failure.getSQLState()).isEqualTo("23514");
                  assertThat(failure.getMessage())
                      .contains("Region owner replacement lacks exact transfer custody");
                });
      }
      // Both the rejected statement and successful control remain speculative.
      tx.execute("ROLLBACK TO SAVEPOINT guarded_owner_replacement");
      connection.rollback();
    }
  }

  private int replaceOwner(DSLContext tx, TransferSqlProof proof, String successor) {
    return tx.execute(
        "UPDATE game_session_region_runtime_status SET"
            + " owner_instance_id=?,executor_fence=nextval('game_session_region_executor_fence_seq'),lease_token_correlation=?"
            + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?",
        successor,
        "e".repeat(64),
        proof.scope.tenantId(),
        proof.scope.gameInstanceId(),
        proof.scope.regionId());
  }

  @Test
  void rawTransferChildInsertSerializesWithCompletionAcrossCurrentAndOlderSnapshots()
      throws Exception {
    try (var proof = new TransferSqlProof();
        var olderSnapshotSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transferId = proof.begin();
      var inserted = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var blockerPid = new AtomicInteger();
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      Future<?> itemInsert =
          executor.submit(() -> {
            try (var connection =
                java.sql.DriverManager.getConnection(
                    rawWorkerUrl(),
                    postgresContainer().getUsername(),
                    postgresContainer().getPassword())) {
              connection.setSchema(schema);
              connection.setAutoCommit(false);
              DSLContext rawSql = DSL.using(connection, SQLDialect.POSTGRES);
              rawSql.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
              proof.insertRawTransferItem(rawSql, transferId, 0);
              blockerPid.set(rawSql.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class));
              inserted.countDown();
              if (!release.await(4, TimeUnit.SECONDS))
                throw new AssertionError("Raw transfer-item gate was not released");
              connection.commit();
            }
            return null;
          });
      awaitGate(
          inserted, itemInsert, "Raw transfer-item insert did not reach its transaction gate");
      Future<String> oldSnapshotCompletion =
          executor.submit(() ->
              sqlStateOf(() ->
                  DSL.using(olderSnapshotSource, SQLDialect.POSTGRES)
                      .transaction(configuration -> {
                        DSLContext tx = DSL.using(configuration);
                        tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                        tx.fetchSingle(
                            "SELECT state FROM game_session_region_owner_transfer WHERE"
                                + " transfer_id=?",
                            transferId);
                        tx.execute(
                            "UPDATE game_session_region_owner_transfer SET"
                                + " state='COMPLETED',"
                                + "new_owner_id='sql-proof-successor',new_owner_fence=?,new_lease_correlation=?"
                                + " WHERE transfer_id=?",
                            proof.prior.executorFence().longValueExact() + 1,
                            "e".repeat(64),
                            transferId);
                      })));
      try {
        assertDatabaseWaitsFor(proof.sql, blockerPid.get());
        assertThat(oldSnapshotCompletion.isDone()).isFalse();
      } finally {
        release.countDown();
      }
      itemInsert.get(10, TimeUnit.SECONDS);
      assertThat(oldSnapshotCompletion.get(10, TimeUnit.SECONDS)).isEqualTo("40001");
      // The READ COMMITTED control must fail on the captured child itself.
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer SET state='COMPLETED',"
                      + "new_owner_id='sql-proof-successor',new_owner_fence=?,new_lease_correlation=?"
                      + " WHERE transfer_id=?",
                  proof.prior.executorFence().longValueExact() + 1,
                  "e".repeat(64),
                  transferId))
          .hasMessageContaining("Captured region transfer requires complete current verification");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("FROZEN");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_region_owner_transfer_item WHERE"
                          + " transfer_id=?",
                      transferId)
                  .get(0, Long.class))
          .isEqualTo(1L);
    }
  }

  @Test
  void lateTransferVerificationWaitsOnAlreadyCompletedLockedParentThenIsRefused() throws Exception {
    try (var proof = new TransferSqlProof();
        var workerDataSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      DSLContext workerSql = DSL.using(workerDataSource, SQLDialect.POSTGRES);
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transferId = proof.begin();
      proof.captureAndFence(transferId);
      proof.verifyPage(transferId);
      boolean verified =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(transferId));
      assertThat(verified).isTrue();
      var installed = proof.install(transferId);
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("COMPLETED");

      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      try (var terminalLock =
          java.sql.DriverManager.getConnection(
              rawWorkerUrl(),
              postgresContainer().getUsername(),
              postgresContainer().getPassword())) {
        terminalLock.setSchema(schema);
        terminalLock.setAutoCommit(false);
        DSLContext terminalSql = DSL.using(terminalLock, SQLDialect.POSTGRES);
        terminalSql.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
        assertThat(
                terminalSql
                    .fetchSingle(
                        "SELECT state FROM game_session_region_owner_transfer"
                            + " WHERE transfer_id=? FOR UPDATE",
                        transferId)
                    .get(0, String.class))
            .isEqualTo("COMPLETED");
        int blockerPid = terminalSql.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);

        String readVerifiedRound =
            "SELECT verified_round FROM game_session_region_owner_transfer_item"
                + " WHERE transfer_id=? AND target_ordinal=0";
        UUID verifiedRound =
            terminalSql.fetchSingle(readVerifiedRound, transferId).get(0, UUID.class);
        UUID lateRound = UUID.randomUUID();
        Future<String> lateVerification =
            executor.submit(() -> {
              try {
                workerSql.execute(
                    "UPDATE game_session_region_owner_transfer_item SET verified_round=?"
                        + " WHERE transfer_id=? AND target_ordinal=0",
                    lateRound,
                    transferId);
                return "COMMITTED";
              } catch (RuntimeException failure) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                  if (cause instanceof org.postgresql.util.PSQLException postgresFailure) {
                    return postgresFailure.getSQLState() + ":" + postgresFailure.getMessage();
                  }
                }
                throw failure;
              }
            });
        try {
          assertDatabaseWaitsFor(proof.sql, blockerPid);
          assertThat(lateVerification.isDone()).isFalse();
        } finally {
          terminalLock.commit();
        }

        assertThat(lateVerification.get(10, TimeUnit.SECONDS))
            .startsWith("23514:")
            .contains("Completed transfer cannot acquire or change custody");
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT state,verification_round FROM game_session_region_owner_transfer"
                            + " WHERE transfer_id=?",
                        transferId)
                    .intoMap())
            .containsEntry("state", "COMPLETED");
        assertThat(proof.sql.fetchSingle(readVerifiedRound, transferId).get(0, UUID.class))
            .isEqualTo(verifiedRound);
      }
    }
  }

  @Test
  void acknowledgedBridgeRetryWaitsBeforeTransitionWhileAuthorizationOwnsRegion() throws Exception {
    var recordingReplayLocks = new AtomicBoolean();
    var replayLocks = new java.util.concurrent.CopyOnWriteArrayList<String>();
    org.jooq.impl.DefaultExecuteListener replayLockObserver =
        new org.jooq.impl.DefaultExecuteListener() {
          @Override
          public void executeStart(ExecuteContext context) {
            String query = context.sql();
            if (!recordingReplayLocks.get() || query == null) {
              return;
            }
            if (query.contains("game_session_region_runtime_status")
                && (query.endsWith("FOR SHARE") || query.endsWith("FOR UPDATE"))) {
              replayLocks.add("region");
            } else if (query.contains("game_session_canonical_binding_transition")
                && query.endsWith("FOR UPDATE")) {
              replayLocks.add("transition");
            }
          }
        };
    try (var proof = new TransferSqlProof(replayLockObserver);
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), Clock.systemUTC());
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution);
        var gate = new RegionRowLockGate();
        var workerDataSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      useBoundedBridgeSql(proof, workerDataSource);
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      Future<?> authorization =
          executor.submit(() ->
              proof
                  .capacity(gate.attach(proof.sql))
                  .authorize(
                      proof.admission,
                      template,
                      account,
                      issuer,
                      proof.execution,
                      transferDeadline()));
      gate.awaitLock();
      recordingReplayLocks.set(true);
      Future<?> replay = executor.submit(proof::replayBridge);
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(replay.isDone()).isFalse();
        assertThat(replayLocks)
            .as("bridge replay requests the region lock before the transition lock")
            .containsExactly("region");
      } finally {
        recordingReplayLocks.set(false);
        gate.release();
      }
      authorization.get(10, TimeUnit.SECONDS);
      replay.get(10, TimeUnit.SECONDS);
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void frozenContinuationWaitsBeforeRegionWhileAcknowledgedBridgeOwnsInventory() throws Exception {
    try (var gate = new InventoryRowLockGate();
        var proof = new TransferSqlProof(gate);
        var workerDataSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      useBoundedBridgeSql(proof, workerDataSource);
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var captured =
          proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id));
      assertThat(captured).hasSize(1);
      var original =
          proof.transfers.within(
              transferDeadline(),
              ignored -> proof.transfers.frozenOriginal(proof.execution.transitionId()));
      String before = proof.transferImage(id);
      gate.arm();
      Future<?> replay = executor.submit(proof::replayBridge);
      gate.awaitLock();
      var continuationLocks = new java.util.concurrent.CopyOnWriteArrayList<String>();
      var observer =
          new ExecuteListener() {
            @Override
            public void executeStart(ExecuteContext context) {
              String query = context.sql();
              if (query != null && query.endsWith("FOR UPDATE")) {
                if (query.contains("game_session_canonical_binding_inventory_clock")) {
                  continuationLocks.add("inventory");
                } else if (query.contains("game_session_region_runtime_status")) {
                  continuationLocks.add("region");
                }
              }
            }
          };
      var continuationRepository =
          proof.transfers(
              DSL.using(
                  proof.sql.configuration().derive(new DefaultExecuteListenerProvider(observer))));
      Future<?> continuation =
          executor.submit(() ->
              continuationRepository.within(
                  transferDeadline(),
                  ignored -> {
                    continuationRepository.requireFrozenOriginal(
                        original, proof.scope, proof.prior);
                    return null;
                  }));
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(continuation.isDone()).isFalse();
        assertThat(continuationLocks).containsExactly("inventory");
      } finally {
        gate.release();
      }
      replay.get(10, TimeUnit.SECONDS);
      continuation.get(10, TimeUnit.SECONDS);
      assertThat(continuationLocks).containsExactly("inventory", "region");
      assertThat(proof.transferImage(id)).isEqualTo(before);
      assertThat(proof.executionState(proof.execution)).isEqualTo("INSTALL_DISPATCHED");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void competingTransferCreatorsKeepOneOriginalIntent() throws Exception {
    try (var proof = new TransferSqlProof();
        var gate = new TransferInsertGate();
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      proof.seedUndeliveredDispatch(proof.execution);
      var firstOwner = proof.transfers(gate.attach(proof.sql));
      Future<UUID> first =
          executor.submit(() ->
              firstOwner.within(
                  transferDeadline(), ignored -> firstOwner.begin(proof.scope, proof.prior)));
      gate.awaitInsert();
      var other = proof.transfers(proof.sql);
      Future<UUID> second =
          executor.submit(() ->
              other.within(transferDeadline(), ignored -> other.begin(proof.scope, proof.prior)));
      try {
        assertDatabaseWaitsFor(proof.sql, gate.backendPid());
        assertThat(second.isDone()).isFalse();
      } finally {
        gate.release();
      }
      UUID retained = first.get(10, TimeUnit.SECONDS);
      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(retained);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_region_owner_transfer"
                          + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                      proof.scope.tenantId(),
                      proof.scope.gameInstanceId(),
                      proof.scope.regionId())
                  .get(0, Long.class))
          .isEqualTo(1L);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  @SuppressWarnings("unchecked")
  void retainedTransferReadbackDisconnectBeforeCommitKeepsPredecessor(boolean duringFinalChecks)
      throws Exception {
    try (var proof = new TransferSqlProof();
        var administrator =
            RedisClient.create(RedisURI.create(REDIS.getHost(), REDIS.getMappedPort(6379)));
        var redis = administrator.connect(ByteArrayCodec.INSTANCE)) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID transfer = proof.begin();
      assertThat(proof.captureAndFence(transfer)).hasSize(1);
      proof.verifyPage(transfer);
      boolean verified =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(transfer));
      assertThat(verified).isTrue();

      var killedClients = new java.util.concurrent.atomic.AtomicReference<Long>();
      var checkedDisconnectedReader = new AtomicBoolean();
      Runnable disconnect =
          () ->
              killedClients.set(
                  redis.sync().clientKill(KillArgs.Builder.user("gamesession_coord_app")));
      var disconnectAfterOwnerWrite =
          ExecuteListener.onExecuteEnd(context -> {
            String statement = context.sql();
            if (!duringFinalChecks
                && statement != null
                && statement.startsWith("UPDATE game_session_region_runtime_status")
                && killedClients.get() == null) {
              disconnect.run();
            }
          });
      var installationSql =
          DSL.using(
              proof
                  .sql
                  .configuration()
                  .derive(new DefaultExecuteListenerProvider(disconnectAfterOwnerWrite)));
      var observedRedis = org.mockito.Mockito.mock(RedisClient.class);
      org.mockito.Mockito.when(observedRedis.connect(ByteArrayCodec.INSTANCE))
          .thenAnswer(ignored -> {
            var actual = proof.redis.connect(ByteArrayCodec.INSTANCE);
            return (io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>)
                java.lang.reflect.Proxy.newProxyInstance(
                    actual.getClass().getClassLoader(),
                    new Class<?>[] {io.lettuce.core.api.StatefulRedisConnection.class},
                    (proxy, method, arguments) -> {
                      if (killedClients.get() != null && method.getName().equals("isOpen")) {
                        checkedDisconnectedReader.set(true);
                      }
                      try {
                        return method.invoke(actual, arguments);
                      } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                      }
                    });
          });
      var coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              installationSql,
              proof.clock,
              proof.transfers,
              new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                  proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags),
              proof.receiver);
      var preparation =
          new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql)
              .findTimelinePreparation(proof.scope)
              .orElseThrow();
      assertThatThrownBy(() ->
              coordinator.install(
                  transfer,
                  proof.scope,
                  proof.prior,
                  "e".repeat(64),
                  "game-session-service",
                  "sql-proof-successor",
                  transferDeadline(),
                  null,
                  preparation,
                  null,
                  budget -> budget::check,
                  budget -> {
                    budget.check();
                    if (duringFinalChecks) disconnect.run();
                  }))
          .isInstanceOf(IllegalStateException.class);

      assertThat(killedClients).hasValue(1L);
      assertThat(checkedDisconnectedReader).isTrue();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.transfers.readCurrent(transfer, 0).controlState()).isEqualTo("FROZEN");
      var installed = proof.install(transfer);
      assertThat(installed.ownerInstanceId()).isEqualTo("sql-proof-successor");
      assertThat(installed.leaseTokenCorrelation()).isEqualTo("e".repeat(64));
      assertThat(installed.executorFence()).isGreaterThan(proof.prior.executorFence());
      assertThat(proof.transfers.readCurrent(transfer, 0).controlState()).isEqualTo("COMPLETED");
      assertThat(installed).isEqualTo(proof.currentOwner());
    }
  }

  @Test
  void successorGrantLossAfterFreezeInsertRollsBackBeforeCommit() throws Exception {
    try (var proof = new TransferSqlProof();
        var gate = new TransferInsertGate();
        var administrator =
            RedisClient.create(RedisURI.create(REDIS.getHost(), REDIS.getMappedPort(6379)));
        var redis = administrator.connect(ByteArrayCodec.INSTANCE);
        ExecutorService worker = Executors.newSingleThreadExecutor()) {
      proof.seedUndeliveredDispatch(proof.execution);
      var original = proof.region.installation();
      byte[] leaseKey = ascii(original.grant.key());
      redis.sync().pexpire(leaseKey, 0);
      assertThat(redis.sync().get(leaseKey)).isNull();
      var guardedTransfers = proof.transfers(gate.attach(proof.sql));
      var receiver =
          new CanonicalGameplayControlledRegionTransferObservationFixture(proof.clock)
              .receiver(guardedTransfers, proof.tags);
      var coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql, proof.clock, guardedTransfers, proof.capacity(proof.sql), receiver);

      var handoff =
          worker.submit(() ->
              CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                  proof.sql,
                  proof.redis,
                  proof.coordinationUri,
                  RedisScriptCatalog.fromContributions(
                      List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution())),
                  original,
                  proof.upstream.resolver,
                  coordinator,
                  transferDeadline()));
      try {
        gate.awaitInsert();
        assertThat(redis.sync().get(leaseKey)).isNotEmpty();
        assertThat(redis.sync().pexpire(leaseKey, 0)).isTrue();
      } finally {
        gate.release();
      }

      assertThatThrownBy(() -> handoff.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class)
          .hasRootCauseMessage("Canonical Game Session region lease is unavailable");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                  .get(0, Long.class))
          .isZero();
    }
  }

  @Test
  void lostCreateReplyKeepsOneOriginalIntent() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                  .get(0, Long.class))
          .isZero();
      assertThatThrownBy(
              () -> {
                proof.transfers.within(
                    transferDeadline(), ignored -> proof.transfers.begin(proof.scope, proof.prior));
                throw new IllegalStateException("Controlled lost reply after transfer creation");
              })
          .hasMessage("Controlled lost reply after transfer creation");
      var retained =
          proof
              .sql
              .fetchSingle("SELECT transfer_id FROM game_session_region_owner_transfer")
              .get(0, UUID.class);
      assertThat(retained).isNotNull();
      String original = proof.transferImage(retained);
      var recreated = proof.transfers(proof.sql);
      UUID replayed =
          recreated.within(
              transferDeadline(), ignored -> recreated.begin(proof.scope, proof.prior));
      assertThat(replayed).isEqualTo(retained);
      assertThat(proof.transferImage(retained)).isEqualTo(original);
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                  .get(0, Long.class))
          .isEqualTo(1L);
    }
  }

  @Test
  void postgresSerializesTheLastTransferParentAcrossRegionsOfTheSameTenant() throws Exception {
    try (var proof = withTransferHistoryBudget(1, 2);
        var workerDataSource = boundedWorkerDataSource(proof);
        ExecutorService executor = Executors.newFixedThreadPool(2)) {
      DSLContext workerSql = DSL.using(workerDataSource, SQLDialect.POSTGRES);
      proof.seedUndeliveredDispatch(proof.execution);
      var otherScope =
          new CanonicalGameplayRegionRuntimeStatusRepository.Source(
              proof.scope.tenantId(),
              proof.scope.gameInstanceId(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              proof.scope.lifecycleEpoch(),
              proof.scope.lifecycleRowVersion(),
              proof.scope.lifecycleRequest(),
              proof.scope.captureId(),
              proof.scope.graphSha256(),
              proof.scope.preparationInputDigest());
      var status = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      var otherPrior =
          status.installOwner(
              otherScope,
              1L,
              null,
              "f".repeat(64),
              "game-session-service",
              "sql-proof-other-region",
              proof.clock.instant());
      var inserted = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var blockerPid = new AtomicInteger();
      String schema = proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class);
      Future<UUID> first =
          executor.submit(() -> {
            try (var connection =
                java.sql.DriverManager.getConnection(
                    rawWorkerUrl(),
                    postgresContainer().getUsername(),
                    postgresContainer().getPassword())) {
              connection.setSchema(schema);
              connection.setAutoCommit(false);
              DSLContext rawSql = DSL.using(connection, SQLDialect.POSTGRES);
              rawSql.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
              UUID transferId = proof.insertRawFrozenTransfer(rawSql);
              blockerPid.set(rawSql.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class));
              inserted.countDown();
              if (!release.await(4, TimeUnit.SECONDS))
                throw new AssertionError("Transfer history reservation gate was not released");
              connection.commit();
              return transferId;
            }
          });
      awaitGate(inserted, first, "First transfer did not reserve the tenant history slot");
      var second =
          executor.submit(() ->
              assertTransferHistoryGuard(
                  () -> proof.insertRawFrozenTransfer(workerSql, otherScope, otherPrior),
                  "Transfer history is exhausted"));
      try {
        assertDatabaseWaitsFor(proof.sql, blockerPid.get());
        assertThat(second.isDone()).isFalse();
      } finally {
        release.countDown();
      }
      UUID winner = first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
      var retained =
          proof.sql.fetchSingle(
              "SELECT transfer_id,region_id,state,reserved_execution_items"
                  + " FROM game_session_region_owner_transfer WHERE tenant_id=?",
              proof.scope.tenantId());
      assertThat(retained.get("transfer_id", UUID.class)).isEqualTo(winner);
      assertThat(retained.get("region_id", UUID.class)).isEqualTo(proof.scope.regionId());
      assertThat(retained.get("state", String.class)).isEqualTo("FROZEN");
      assertThat(retained.get("reserved_execution_items", Integer.class)).isEqualTo(1);
      assertThat(proof.itemImage(winner)).isEqualTo("[]");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(status.find(otherScope)).contains(otherPrior);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void transferCompletionRequiresQualifiedSuccessorAtCommit(boolean installPausedSuccessor)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      // Settle the fixture's precharge so only successor qualification blocks completion.
      proof.settle(proof.execution, UUID.randomUUID());
      UUID transfer = proof.insertRawFrozenTransfer(proof.sql);
      String frozen = proof.transferImage(transfer);
      String successor = "sql-proof-successor";
      String lease = "e".repeat(64);
      var reachedCommit = new java.util.concurrent.atomic.AtomicBoolean();
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                DSLContext transaction = DSL.using(configuration);
                long fence =
                    transaction
                        .fetchSingle("SELECT nextval('game_session_region_executor_fence_seq')")
                        .get(0, Long.class);
                // The deferred guard permits the completion statement but refuses the commit.
                assertThat(
                        transaction.execute(
                            "UPDATE game_session_region_owner_transfer"
                                + " SET state='COMPLETED',new_owner_id=?,new_owner_fence=?,new_lease_correlation=?"
                                + " WHERE transfer_id=? AND state='FROZEN'",
                            successor,
                            fence,
                            lease,
                            transfer))
                    .isEqualTo(1);
                if (installPausedSuccessor) {
                  assertThat(
                          transaction.execute(
                              "UPDATE game_session_region_runtime_status"
                                  + " SET owner_service='game-session-service',owner_instance_id=?,"
                                  + " executor_fence=?,lease_token_correlation=?,paused=true"
                                  + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?"
                                  + " AND region_epoch=?",
                              successor,
                              fence,
                              lease,
                              proof.scope.tenantId(),
                              proof.scope.gameInstanceId(),
                              proof.scope.regionId(),
                              proof.prior.regionEpoch()))
                      .isEqualTo(1);
                }
                reachedCommit.set(true);
              }))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getServerErrorMessage()).isNotNull();
                assertThat(failure.getServerErrorMessage().getMessage())
                    .isEqualTo("Region transfer completion lacks its exact installed successor");
              });
      assertThat(reachedCommit).as("transaction callback reached the commit boundary").isTrue();
      assertThat(proof.transferImage(transfer)).isEqualTo(frozen);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);

      var installed = proof.rawCompleteAndInstall(transfer, successor, lease, false);
      assertThat(installed.ownerInstanceId()).isEqualTo(successor);
      assertThat(installed.leaseTokenCorrelation()).isEqualTo(lease);
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transfer)
                  .get(0, String.class))
          .isEqualTo("COMPLETED");
    }
  }

  @Test
  void firstFenceDispatchPinsIncarnationForAllCapturedExecutions() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var first = proof.execution;
      var second = proof.newIndependentControlledOriginExecution();
      proof.seedUndeliveredDispatch(first);
      proof.seedUndeliveredDispatch(second);
      UUID transfer = proof.begin();
      var captured =
          proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(transfer));
      assertThat(captured)
          .extracting(item -> item.execution().digest())
          .containsExactlyInAnyOrder(first.digest(), second.digest());

      var firstItem = captured.getFirst();
      long firstDeadline = transferDeadline();
      var firstDispatch =
          proof.transfers.within(
              firstDeadline,
              budget ->
                  proof.transfers.fenceDispatch(
                      firstItem,
                      proof.receiver.observeForRegionOwnerTransfer(
                          transfer, firstItem.ordinal(), budget)));
      assertThat(firstDispatch.receiptId()).isNotNull();
      String incarnation = firstDispatch.incarnationDigest();
      assertThat(incarnation).isNotBlank();
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT incarnation_digest FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transfer)
                  .get(0, String.class))
          .isEqualTo(incarnation);
      String pinned = proof.transferImage(transfer);
      String items = proof.itemImage(transfer);

      var secondItem = captured.getLast();
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer_item"
                      + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?"
                      + " WHERE transfer_id=? AND target_ordinal=? AND execution_digest=?",
                  UUID.randomUUID(),
                  incarnation,
                  transfer,
                  secondItem.ordinal(),
                  secondItem.execution().digest()))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("First fence dispatch requires empty preparation custody");
              });
      assertThat(proof.transferImage(transfer)).isEqualTo(pinned);
      assertThat(proof.itemImage(transfer)).isEqualTo(items);

      String differentIncarnation = "sha256:" + "0".repeat(64);
      assertThat(differentIncarnation).isNotEqualTo(incarnation);
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer_item"
                      + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?,"
                      + " fence_prepare_ids=ARRAY[]::uuid[]"
                      + " WHERE transfer_id=? AND target_ordinal=? AND execution_digest=?",
                  UUID.randomUUID(),
                  differentIncarnation,
                  transfer,
                  secondItem.ordinal(),
                  secondItem.execution().digest()))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains(
                        "Region fence dispatch requires an unfenced frozen original with its exact bound incarnation");
              });
      assertThat(proof.transferImage(transfer)).isEqualTo(pinned);
      assertThat(proof.itemImage(transfer)).isEqualTo(items);

      long secondDeadline = transferDeadline();
      var secondDispatch =
          proof.transfers.within(
              secondDeadline,
              budget ->
                  proof.transfers.fenceDispatch(
                      secondItem,
                      proof.receiver.observeForRegionOwnerTransfer(
                          transfer, secondItem.ordinal(), budget)));
      assertThat(secondDispatch.receiptId()).isNotNull().isNotEqualTo(firstDispatch.receiptId());
      assertThat(secondDispatch.incarnationDigest()).isEqualTo(incarnation);
      assertThat(
              proof
                  .sql
                  .fetch(
                      "SELECT fence_dispatch_id FROM game_session_region_owner_transfer_item"
                          + " WHERE transfer_id=? AND fence_dispatch_incarnation=? ORDER BY target_ordinal",
                      transfer,
                      incarnation)
                  .getValues(0, UUID.class))
          .containsExactly(firstDispatch.receiptId(), secondDispatch.receiptId());
      assertThat(proof.transferImage(transfer)).isEqualTo(pinned);
    }
  }

  @Test
  void undispatchedChargeRefusesTheFreezeSoItsDenialStillSettlesBeforeHandoff() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var original = proof.execution;
      // This stack settles only an exact denial of a possible send.
      proof.authorizeAccountSend(original);
      // The freeze is refused first, so the region never reaches the state where settlement
      // (which needs an unfrozen selected owner) and transfer completion block each other.
      assertThatThrownBy(() -> proof.insertRawFrozenTransfer(proof.sql))
          .hasMessageContaining("Undispatched capacity charge blocks region transfer freeze");
      var runtime = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);
      assertThatThrownBy(() ->
              runtime.installOwner(
                  proof.scope,
                  proof.prior.regionEpoch(),
                  proof.prior,
                  "e".repeat(64),
                  "game-session-service",
                  "charge-successor",
                  proof.clock.instant(),
                  null,
                  runtime.findTimelinePreparation(proof.scope).orElseThrow(),
                  null))
          .hasStackTraceContaining("Unsettled Account send prevents region owner replacement");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                  .get(0, Long.class))
          .isZero();
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              original.selectedOwnerId(), original.selectedOwnerFence());
      var denial = new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID());
      proof
          .capacity(proof.sql)
          .settleDeniedCharge(
              proof.admission, original.request(), selected, denial, transferDeadline());
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_denial_id FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      original.request().admissionAttemptId())
                  .get(0, UUID.class))
          .isEqualTo(denial.durableDenialId());
      UUID transfer = proof.insertRawFrozenTransfer(proof.sql);
      assertThat(
              proof
                  .rawCompleteAndInstall(transfer, "charge-successor", "e".repeat(64), false)
                  .ownerInstanceId())
          .isEqualTo("charge-successor");
    }
  }

  @Test
  void firstFenceReceiptNeedsRecordedDispatchButExactReceiptCarriesForward() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      String receiptSql =
          "UPDATE game_session_region_owner_transfer_item SET fence_readback=?,"
              + "incarnation_digest=?,before_payload_digest=?,after_payload_digest=?"
              + " WHERE transfer_id=?";
      String digest = "sha256:" + "a".repeat(64);
      byte[] readback = ascii("controlled-readback");
      UUID first = proof.insertRawFrozenTransfer(proof.sql);
      proof.insertRawTransferItem(proof.sql, first, 0);
      String undispatched = proof.itemImage(first);
      assertThatThrownBy(
              () -> proof.sql.execute(receiptSql, readback, digest, digest, digest, first))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("requires a recorded dispatch or an earlier exact receipt");
      assertThat(proof.itemImage(first)).isEqualTo(undispatched);

      proof.retainControlledTransferReceipt(first);
      var installed = proof.rawCompleteAndInstall(first, "carry-successor", "e".repeat(64), false);
      UUID second = proof.insertRawFrozenTransfer(proof.sql, proof.scope, installed);
      proof.insertRawTransferItem(proof.sql, second, 0);
      byte[] other = ascii("other-readback");
      assertThatThrownBy(() -> proof.sql.execute(receiptSql, other, digest, digest, digest, second))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("requires a recorded dispatch or an earlier exact receipt");
      // The same receipt under a different storage incarnation is not a carry-forward.
      String otherIncarnation = "sha256:" + "b".repeat(64);
      assertThatThrownBy(() ->
              proof.sql.execute(receiptSql, readback, otherIncarnation, digest, digest, second))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("requires a recorded dispatch or an earlier exact receipt");
      // This stack binds the parent incarnation before any item receipt is retained.
      proof.sql.execute(
          "UPDATE game_session_region_owner_transfer SET incarnation_digest=? WHERE transfer_id=?",
          digest,
          second);
      String boundItem = proof.itemImage(second);
      assertThatThrownBy(() -> proof.sql.execute(receiptSql, other, digest, digest, digest, second))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("requires a recorded dispatch or an earlier exact receipt");
      assertThat(proof.itemImage(second)).isEqualTo(boundItem);
      assertThat(proof.sql.execute(receiptSql, readback, digest, digest, digest, second))
          .isEqualTo(1);
    }
  }

  private static void useBoundedBridgeSql(
      TransferSqlProof proof, HikariDataSource workerDataSource) {
    // Keep the installed owner and lock listeners. The two workers and observer can borrow
    // concurrently from the timeout-configured pool.
    workerDataSource.setMaximumPoolSize(4);
    var provider = new org.jooq.impl.DataSourceConnectionProvider(workerDataSource);
    proof
        .sql
        .configuration()
        .set(provider)
        .set(new org.jooq.impl.DefaultTransactionProvider(provider));
  }

  /** Raw worker connections get finite timeouts so a stalled reply cannot hang the test. */
  private String rawWorkerUrl() {
    String url = postgresContainer().getJdbcUrl();
    return url + (url.contains("?") ? "&" : "?") + "connectTimeout=3&socketTimeout=30";
  }

  private HikariDataSource boundedWorkerDataSource(TransferSqlProof proof) {
    var dataSource = new HikariDataSource();
    dataSource.setDriverClassName(postgresContainer().getDriverClassName());
    dataSource.setJdbcUrl(rawWorkerUrl());
    dataSource.setUsername(postgresContainer().getUsername());
    dataSource.setPassword(postgresContainer().getPassword());
    dataSource.setSchema(proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class));
    dataSource.setMaximumPoolSize(2);
    return dataSource;
  }
}
