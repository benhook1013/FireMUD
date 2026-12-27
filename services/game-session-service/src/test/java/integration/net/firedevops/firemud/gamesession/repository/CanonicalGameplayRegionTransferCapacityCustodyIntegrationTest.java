package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.CommandType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListener;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.util.PSQLException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanonicalGameplayRegionTransferCapacityCustodyIntegrationTest
    extends CanonicalGameplayRegionRuntimeStatusRepositoryIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  private DSLContext boundedWorkerSql(TransferSqlProof proof) {
    var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    var settings = proof.fixture.databaseSettings();
    String jdbcUrl = settings.url();
    dataSource.setUrl(jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "socketTimeout=20");
    dataSource.setUsername(proof.fixture.databaseSettings().username());
    dataSource.setPassword(proof.fixture.databaseSettings().password());
    return DSL.using(dataSource, proof.sql.dialect());
  }

  private static String boundedControlUrl(TransferSqlProof proof) {
    String url = proof.fixture.databaseSettings().url();
    return url + (url.contains("?") ? "&" : "?") + "connectTimeout=3&socketTimeout=10";
  }

  private static CanonicalGameplayOriginalNewFinalAdmissionCoordinator denialCoordinator(
      TransferSqlProof proof,
      CanonicalGameplayBindingInventoryRepository inventory,
      AccountTenantCapacityClient capacity) {
    return new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
        inventory,
        mock(),
        mock(),
        mock(),
        proof.region.owner(),
        mock(),
        mock(),
        proof.clock,
        capacity,
        proof.capacity(proof.sql));
  }

  @Test
  void transferUsesRetainedBridgeNamespaceWhenReaderConfigurationDiffers() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);

      // The current reader is configured for another workload namespace. The retained bridge
      // obligation remains authoritative for this original and must select its own namespace.
      assertThat(
              proof.sql.fetchCount(
                  DSL.table("game_session_tenant_canonical_claim"),
                  DSL.field("target_namespace", String.class).eq("reader")))
          .isZero();
      var readerTags = new CanonicalGameplayTenantGameplayTagRepository(proof.sql, "reader", 1);
      var transfers =
          new CanonicalGameplayRegionOwnerTransferRepository(proof.sql, proof.clock, readerTags);
      var receiver =
          new CanonicalGameplayControlledRegionTransferObservationFixture(proof.clock)
              .receiver(transfers, readerTags);
      var readerCapacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, proof.redis, proof.scripts, proof.clock, readerTags);
      var readerCoordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql, proof.clock, transfers, readerCapacity, receiver);
      proof.transfers = transfers;
      proof.receiver = receiver;

      UUID transferId = proof.begin();
      var captured = transfers.within(transferDeadline(), ignored -> transfers.capture(transferId));

      assertThat(captured).hasSize(1);
      assertThat(captured.getFirst().assignment().workloadNamespace()).isEqualTo("test");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT workload_namespace FROM game_session_region_owner_transfer_item"
                          + " WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("test");
      var item = captured.getFirst();
      proof.fence(item, readerCapacity);
      boolean verified =
          transfers.within(
              transferDeadline(),
              budget -> {
                var page = transfers.page(transferId, transfers.verificationCursor(transferId));
                assertThat(page).hasSize(1);
                var retained = page.getFirst();
                assertThat(retained.ordinal()).isEqualTo(item.ordinal());
                assertThat(retained.assignment().workloadNamespace()).isEqualTo("test");
                var before =
                    receiver.observeForRegionOwnerTransfer(transferId, retained.ordinal(), budget);
                var physical =
                    readerCapacity
                        .forTransferBudget(budget)
                        .readTransferFence(retained, budget.absoluteDeadlineMillis());
                var after =
                    receiver.observeForRegionOwnerTransfer(transferId, retained.ordinal(), budget);
                transfers.retainVerification(retained, physical, before, after);
                return transfers.finishVerification(transferId);
              });
      assertThat(verified).isTrue();
      var installed = proof.install(readerCoordinator, transferId, transferDeadline());
      assertThat(installed.executorFence()).isGreaterThan(proof.prior.executorFence());
      assertThat(proof.currentOwner()).isEqualTo(installed);
    }
  }

  @Test
  void retainedDenialUsesItsExactBridgeNamespaceAfterSuccessorInstallation() throws Exception {
    try (var proof = new TransferSqlProof(true)) {
      var original = proof.execution;
      var denial = UUID.randomUUID();
      proof.settle(original, denial);
      var decision = proof.fixture.recordOriginalAccountAbort().originalDecision();

      UUID transferId = proof.begin();
      var installed = installSuccessor(proof, transferId);
      var readerTags = new CanonicalGameplayTenantGameplayTagRepository(proof.sql, "reader", 1);
      var retained =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                  proof.sql, proof.redis, proof.scripts, proof.clock, readerTags)
              .reconcileAbortedDenial(decision, original.request(), installed, transferDeadline());

      assertThat(retained)
          .isNotNull()
          .extracting(CanonicalGameplayCapacityEvidenceBudget.RetainedCharge::accountDenial)
          .isEqualTo(new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denial));
      assertThat(
              proof.sql.fetchCount(
                  DSL.table("game_session_tenant_canonical_claim"),
                  DSL.field("target_namespace", String.class).eq("reader")))
          .isZero();
      assertThat(
              proof.sql.fetchCount(
                  DSL.table("game_session_tenant_canonical_claim"),
                  DSL.field("target_namespace", String.class).eq("test")))
          .isOne();
      assertThat(proof.currentOwner()).isEqualTo(installed.status);
    }
  }

  @Test
  void capacitySendOwnerClassifiesMissingBridgeScopeAsCheckViolation() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var original = proof.execution;
      var before = readCharge(proof, original);
      String checkOwner = "SELECT require_gs_capacity_send_owner(?, ?, ?, ?)";
      proof.sql.fetch(
          checkOwner,
          original.request().identity().tenantId(),
          original.transitionId(),
          original.selectedOwnerId(),
          original.selectedOwnerFence());
      assertThatThrownBy(() ->
              proof.sql.fetch(
                  checkOwner,
                  original.request().identity().tenantId(),
                  UUID.randomUUID(),
                  original.selectedOwnerId(),
                  original.selectedOwnerFence()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      assertThat(readCharge(proof, original)).isEqualTo(before);
    }
  }

  @Test
  void successorKeepsPossibleAcceptedEffectUnderExecutionCustody() throws Exception {
    try (var proof = new TransferSqlProof(true)) {
      var original = proof.execution;
      proof.seedUndeliveredDispatch(original);
      UUID transferId = proof.begin();
      assertThat(proof.itemImage(transferId)).isEqualTo("[]");

      var installed = installSuccessor(proof, transferId);
      assertThat(installed.status.executorFence().longValueExact())
          .isGreaterThan(original.selectedOwnerFence());
      assertThat(proof.executionState(original)).isEqualTo("INSTALL_DISPATCHED");

      var beforeDenial = readCharge(proof, original);
      assertThat(beforeDenial).containsEntry("account_denial_id", null);
      var decision = proof.fixture.recordOriginalAccountAbort().originalDecision();
      var client = mock(AccountTenantCapacityClient.class);
      var coordinator =
          denialCoordinator(
              proof, new CanonicalGameplayBindingInventoryRepository(proof.sql), client);
      assertThatThrownBy(() ->
              coordinator.completeOriginalNew(
                  decision, "unused", installed, 120_000L, transferDeadline(), original.request()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Original NEW final admission could not be safely confirmed; retry the exact original operation")
          .cause()
          .isInstanceOfSatisfying(
              CanonicalGameplayBindingInventoryConflictException.class,
              refusal -> {
                assertThat(refusal)
                    .hasMessage(
                        "Only a provisional or committed original NEW can be a final source");
                var suppressed = refusal.getSuppressed();
                assertThat(suppressed).hasSize(1);
                assertThat(suppressed[0])
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Original NEW capacity evidence budget is unavailable")
                    .hasStackTraceContaining(
                        "CanonicalGameplayCapacityEvidenceBudget.readRetainedDenial");
              });
      verifyNoInteractions(client);
      assertThat(readCharge(proof, original)).isEqualTo(beforeDenial);
      assertThat(proof.executionState(original)).isEqualTo("INSTALL_DISPATCHED");
      assertThat(proof.currentOwner()).isEqualTo(installed.status);
    }
  }

  private CanonicalGameplayRegionLeaseOwner.Installation installSuccessor(
      TransferSqlProof proof, UUID transferId) throws Exception {
    var original = proof.region.installation();
    try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
      connection.sync().pexpire(ascii(original.grant.key()), 0);
      assertThat(connection.sync().get(ascii(original.grant.key()))).isNull();
    }
    proof.recreateTransferOwners();
    var installed =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            proof.sql,
            proof.redis,
            proof.coordinationUri,
            RedisScriptCatalog.fromContributions(
                List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution())),
            original,
            proof.upstream.resolver,
            proof.coordinator,
            transferDeadline());
    if (transferId != null) {
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      transferId)
                  .get(0, String.class))
          .isEqualTo("COMPLETED");
    } else {
      assertThat(proof.currentOwner()).isEqualTo(installed.status);
    }
    return installed;
  }

  private static java.util.Map<String, Object> readCharge(
      TransferSqlProof proof, OriginalNewCapacityExecution original) {
    return proof
        .sql
        .fetchSingle(
            "SELECT account_send_state,account_denial_id,account_denial_kind"
                + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
            original.request().admissionAttemptId())
        .intoMap();
  }

  @Test
  void restoredPreparedReceiptCannotReapplyAfterDurableIssuance() throws Exception {
    try (var proof = new TransferSqlProof();
        var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
      var applySubmissions = new AtomicInteger();
      var recoveringRetainedReceipt = new AtomicBoolean();
      var recoveredActions = new java.util.concurrent.ConcurrentLinkedQueue<ReceiptAction>();
      var legacyFencesDuringRecovery = new AtomicInteger();
      var observedRedis =
          recordingTransferRedis(
              proof.redis,
              (action, cutoff) -> {
                if (action == ReceiptAction.APPLY) applySubmissions.incrementAndGet();
                if (recoveringRetainedReceipt.get()) recoveredActions.add(action);
              },
              () -> {
                if (recoveringRetainedReceipt.get()) legacyFencesDuringRecovery.incrementAndGet();
              });
      var originalCapacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      long deadline = transferDeadline();
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            originalCapacity.forTransferBudget(budget).fenceForTransfer(item, dispatch, deadline);
            return null;
          });
      assertThat(applySubmissions.getAndSet(0)).as("initial APPLY submission").isOne();
      byte[] receipt =
          ascii(
              "session:game:capacity-transfer-receipt:{"
                  + item.assignment().tenantGameplayTag()
                  + "}:"
                  + item.execution().request().admissionAttemptId());
      var commands = connection.sync();
      assertThat(new String(commands.hget(receipt, ascii("state")), StandardCharsets.US_ASCII))
          .isEqualTo("APPLIED");
      // Simulate same-incarnation rollback, not a detectable reset. It must never grant APPLY
      // again.
      commands.hset(receipt, ascii("state"), ascii("PREPARED"));
      assertThat(proof.physicalExecutionExists(item.execution())).isTrue();
      String retained = proof.itemImage(id);
      proof.recreateTransferOwners();
      recoveringRetainedReceipt.set(true);
      var recoveredCapacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      assertThatThrownBy(() -> proof.fence(item, recoveredCapacity))
          .isInstanceOf(IllegalStateException.class);
      assertThat(legacyFencesDuringRecovery.get())
          .as("receipt recovery observes retained state without a legacy FENCE submission")
          .isZero();
      assertThat(applySubmissions.get()).as("APPLY submissions during recovery").isZero();
      assertThat(List.copyOf(recoveredActions))
          .as("restored receipt recovery is read-only")
          .isIn(
              List.of(ReceiptAction.OBSERVE),
              List.of(ReceiptAction.READ_PREPARED, ReceiptAction.OBSERVE));
      assertThat(proof.physicalExecutionExists(item.execution())).isTrue();
      assertThat(proof.itemImage(id)).isEqualTo(retained);
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer_item SET fence_apply_issued=false WHERE transfer_id=?",
                  id))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage()).contains("Apply issuance cannot be reset");
              });
      assertThat(proof.itemImage(id)).isEqualTo(retained);
      assertThat(proof.itemImage(id)).contains("\"fence_apply_issued\": true");
    }
  }

  @Test
  void preparationSubmissionIsOneUseAndHistoryIsBounded() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      long deadline = transferDeadline();
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            String beforeExpiredClaim = proof.itemImage(id);
            assertThatThrownBy(() -> dispatch.issuePreparation(System.nanoTime()))
                .isInstanceOf(IllegalStateException.class);
            assertThat(proof.itemImage(id)).isEqualTo(beforeExpiredClaim);
            long claimCutoff =
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget.remainingMillis());
            var submission = dispatch.issuePreparation(claimCutoff);
            assertThat(submission.takeSubmission(item, dispatch.receiptId())).isNotNull();
            assertThatThrownBy(() -> submission.takeSubmission(item, dispatch.receiptId()))
                .isInstanceOf(IllegalStateException.class);
            for (int index = 1; index < 15; index++) {
              assertThat(dispatch.issuePreparation(claimCutoff)).isNotNull();
            }
            var actions = new java.util.concurrent.CopyOnWriteArrayList<ReceiptAction>();
            var observedRedis =
                recordingTransferRedis(
                    proof.redis,
                    (action, cutoff) -> actions.add(action),
                    () -> {
                      throw new AssertionError("Preparation submitted a legacy FENCE");
                    });
            var finalOwner =
                new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    observedRedis,
                    proof.scripts,
                    proof.clock,
                    proof.tags.withCapacityExecutionDsl(budget.sql(proof.sql)),
                    () ->
                        CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                            observedRedis, budget),
                    budget::remainingMillis,
                    budget::awaitAsyncClose);
            var lastPrepared =
                finalOwner.prepareTransferReceipt(
                    item.execution(), item.candidate(), item.assignment(), dispatch, deadline);
            assertThat(dispatch.issuePreparation(claimCutoff)).isNull();
            String receiptKey =
                CanonicalGameplaySessionRedisKeys.capacityTransferReceipt(
                    item.assignment().tenantGameplayTag(),
                    item.execution().request().admissionAttemptId());
            try (var receiptReader = proof.redis.connect(io.lettuce.core.codec.StringCodec.UTF8)) {
              var retained = receiptReader.sync().hgetall(receiptKey);
              assertThat(retained).isNotEmpty();
              var recovered =
                  finalOwner.prepareTransferReceipt(
                      item.execution(), item.candidate(), item.assignment(), dispatch, deadline);
              assertThat(recovered.nonce()).isEqualTo(lastPrepared.nonce());
              assertThat(actions)
                  .containsExactly(ReceiptAction.PREPARE, ReceiptAction.READ_PREPARED);
              assertThat(receiptReader.sync().hgetall(receiptKey)).isEqualTo(retained);
              dispatch.seal(recovered);
            }
            assertThat(dispatch.sealedNonce()).isEqualTo(lastPrepared.nonce());
            assertThat(proof.itemImage(id)).contains("\"fence_apply_issued\": false");
            return null;
          });
      assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "stalled after commit: {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void lostApplyIssuanceCommitAcknowledgementNeverDispatchesOrRearms(boolean stallAfterCommit)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      var failed = new AtomicBoolean();
      var allowCommitReply = new CountDownLatch(1);
      var stalledLoan = new AtomicReference<java.sql.Connection>();
      var retiredLoan = new java.util.concurrent.CompletableFuture<Void>();
      var delegate =
          (org.jooq.impl.DataSourceConnectionProvider)
              proof.sql.configuration().connectionProvider();
      record Loan(
          java.sql.Connection pooled,
          CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer retirer) {}
      var connections =
          java.util.Collections.synchronizedMap(
              new java.util.IdentityHashMap<java.sql.Connection, Loan>());
      class RetireableCommitProbeProvider
          implements org.jooq.ConnectionProvider,
              CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer {
        public java.sql.Connection acquire() {
          var actual = delegate.acquire();
          CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer retirer;
          try {
            retirer =
                CanonicalGameplayOriginalNewCapacityExecutionBudget.capturePooledConnection(
                    delegate, actual);
          } catch (java.sql.SQLException failure) {
            delegate.release(actual);
            throw new org.jooq.exception.DataAccessException(
                "Could not capture the probe loan's PostgreSQL driver", failure);
          }
          var proxy =
              (java.sql.Connection)
                  java.lang.reflect.Proxy.newProxyInstance(
                      java.sql.Connection.class.getClassLoader(),
                      new Class<?>[] {java.sql.Connection.class},
                      (object, method, args) -> {
                        Object result;
                        try {
                          result = method.invoke(actual, args);
                        } catch (java.lang.reflect.InvocationTargetException error) {
                          throw error.getCause();
                        }
                        if (method.getName().equals("commit")
                            && !failed.get()
                            && Boolean.TRUE.equals(
                                proof
                                    .sql
                                    .fetchSingle(
                                        "SELECT fence_apply_issued FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                                        id)
                                    .get(0, Boolean.class))
                            && failed.compareAndSet(false, true)) {
                          if (stallAfterCommit) {
                            stalledLoan.set(actual);
                            if (!allowCommitReply.await(10, TimeUnit.SECONDS)) {
                              throw new AssertionError("APPLY commit reply probe was not released");
                            }
                          }
                          throw new java.sql.SQLException(
                              "Controlled lost APPLY issuance commit acknowledgement");
                        }
                        return result;
                      });
          connections.put(proxy, new Loan(actual, retirer));
          return proxy;
        }

        @Override
        public void release(java.sql.Connection connection) {
          delegate.release(connections.remove(connection).pooled());
        }

        @Override
        public void retire(java.sql.Connection connection) throws java.sql.SQLException {
          var loan = connections.get(connection);
          loan.retirer().retire(loan.pooled());
          if (loan.pooled() == stalledLoan.get()) retiredLoan.complete(null);
        }
      }
      var provider = new RetireableCommitProbeProvider();
      var broken =
          new CanonicalGameplayRegionOwnerTransferRepository(
              DSL.using(proof.sql.configuration().derive(provider)), proof.clock, proof.tags);
      var receiptActions = new java.util.concurrent.CopyOnWriteArrayList<ReceiptAction>();
      var legacyFenceSubmissions = new AtomicInteger();
      var observedRedis =
          recordingTransferRedis(
              proof.redis,
              (action, cutoff) -> receiptActions.add(action),
              legacyFenceSubmissions::incrementAndGet);
      var capacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      long deadline = transferDeadline();
      org.assertj.core.api.ThrowableAssert.ThrowingCallable run =
          () ->
              broken.within(
                  deadline,
                  budget -> {
                    var before =
                        proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
                    var dispatch = broken.fenceDispatch(item, before);
                    return capacity
                        .forTransferBudget(budget)
                        .fenceForTransfer(item, dispatch, deadline);
                  });
      if (stallAfterCommit) {
        try {
          assertThatThrownBy(run)
              .isInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
          assertThat(stalledLoan.get()).as("commit reached the withheld reply").isNotNull();
          retiredLoan.get(2, TimeUnit.SECONDS);
        } finally {
          allowCommitReply.countDown();
        }
        var permits =
            (java.util.concurrent.Semaphore)
                java.util.Objects.requireNonNull(
                    org.springframework.test.util.ReflectionTestUtils.getField(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                        "BACKGROUND_OPERATIONS"));
        int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
        assertThat(permits.tryAcquire(slots, 2, TimeUnit.SECONDS))
            .as("all background permits return after the stalled JDBC loan is retired")
            .isTrue();
        permits.release(slots);
      } else {
        assertThatThrownBy(run)
            .isInstanceOf(RuntimeException.class)
            .hasStackTraceContaining("Controlled lost APPLY issuance commit acknowledgement");
      }
      assertThat(failed).isTrue();
      assertThat(receiptActions)
          .as("receipt operations before recovery")
          .containsExactly(ReceiptAction.PREPARE, ReceiptAction.READ_PREPARED);
      assertThat(legacyFenceSubmissions.get()).as("legacy FENCE after ambiguous commit").isZero();
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT fence_apply_issued FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                      id)
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
      String retained = proof.itemImage(id);
      proof.recreateTransferOwners();
      var recreatedCapacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      assertThatThrownBy(() -> proof.fence(item, recreatedCapacity))
          .isInstanceOf(IllegalStateException.class);
      assertThat(List.copyOf(receiptActions))
          .as("recreated-owner retry only observes the receipt")
          .isIn(
              List.of(ReceiptAction.PREPARE, ReceiptAction.READ_PREPARED, ReceiptAction.OBSERVE),
              List.of(
                  ReceiptAction.PREPARE,
                  ReceiptAction.READ_PREPARED,
                  ReceiptAction.READ_PREPARED,
                  ReceiptAction.OBSERVE));
      assertThat(legacyFenceSubmissions.get()).as("legacy FENCE on recreated-owner retry").isZero();
      assertThat(proof.itemImage(id)).isEqualTo(retained);
      assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
    }
  }

  @Test
  void competingOwnersIssueApplyExactlyOnce() throws Exception {
    var issued = new java.util.concurrent.atomic.AtomicInteger();
    var applied = new java.util.concurrent.atomic.AtomicInteger();
    var legacyFences = new AtomicInteger();
    var claimUpdated = new java.util.concurrent.CountDownLatch(1);
    var releaseClaim = new java.util.concurrent.CountDownLatch(1);
    var claimBackendPid = new java.util.concurrent.atomic.AtomicInteger();
    var listener =
        new DefaultExecuteListener() {
          @Override
          public void executeEnd(ExecuteContext context) {
            String statement = context.sql();
            if (statement != null
                && statement.contains("SET fence_apply_issued=true")
                && context.rows() == 1) {
              issued.incrementAndGet();
              if (claimUpdated.getCount() != 0) {
                try (var query = context.connection().createStatement();
                    var rows = query.executeQuery("SELECT pg_backend_pid()")) {
                  assertThat(rows.next()).isTrue();
                  claimBackendPid.set(rows.getInt(1));
                } catch (java.sql.SQLException failure) {
                  throw new IllegalStateException(
                      "Could not identify the APPLY claim connection", failure);
                }
                claimUpdated.countDown();
                try {
                  if (!releaseClaim.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new AssertionError("APPLY claim transaction was not released");
                  }
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(
                      "APPLY claim transaction wait was interrupted", interrupted);
                }
              }
            }
          }
        };
    try (var proof = new TransferSqlProof(listener)) {
      proof.seedUndeliveredDispatch(proof.execution);
      var observedRedis =
          recordingTransferRedis(
              proof.redis,
              (action, cutoff) -> {
                if (action == ReceiptAction.APPLY) applied.incrementAndGet();
              },
              legacyFences::incrementAndGet);
      var capacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      proof.transfers.within(
          transferDeadline(),
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var first = proof.transfers.fenceDispatch(item, before);
            var redisOwner =
                new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    proof.redis,
                    proof.scripts,
                    proof.clock,
                    proof.tags.forCapacityExecution(budget),
                    () ->
                        CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                            proof.redis, budget),
                    budget::remainingMillis,
                    budget::awaitAsyncClose);
            var prepared =
                redisOwner.prepareTransferReceipt(
                    item.execution(),
                    item.candidate(),
                    item.assignment(),
                    first,
                    budget.absoluteDeadlineMillis());
            first.seal(prepared);
            return null;
          });
      var callersReady = new java.util.concurrent.CyclicBarrier(2);
      var ready = new java.util.concurrent.CountDownLatch(2);
      var start = new java.util.concurrent.CountDownLatch(1);
      try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
        java.util.concurrent.Callable<Boolean> race =
            () -> {
              callersReady.await(10, TimeUnit.SECONDS);
              try {
                long deadline = transferDeadline();
                proof.transfers.within(
                    deadline,
                    budget -> {
                      var before =
                          proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
                      var dispatch = proof.transfers.fenceDispatch(item, before);
                      assertThat(dispatch.sealed()).isTrue();
                      ready.countDown();
                      try {
                        if (!start.await(budget.remainingMillis(), TimeUnit.MILLISECONDS))
                          throw new AssertionError("race start timed out");
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("race start was interrupted", interrupted);
                      }
                      var actual =
                          capacity
                              .forTransferBudget(budget)
                              .fenceForTransfer(item, dispatch, deadline);
                      var after =
                          proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
                      proof.transfers.retainFence(item, actual, before, after);
                      return null;
                    });
                return true;
              } catch (IllegalStateException held) {
                return false;
              }
            };
        var first = executor.submit(race);
        var second = executor.submit(race);
        assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        start.countDown();
        try {
          assertThat(claimUpdated.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
          assertThat(claimBackendPid.get()).isPositive();
          assertDatabaseWaitsFor(proof.sql, claimBackendPid.get());
          assertThat(first.isDone()).isFalse();
          assertThat(second.isDone()).isFalse();
        } finally {
          releaseClaim.countDown();
        }
        boolean firstCompleted = first.get(15, java.util.concurrent.TimeUnit.SECONDS);
        boolean secondCompleted = second.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(firstCompleted || secondCompleted).isTrue();
      }
      assertThat(issued.get()).isEqualTo(1);
      assertThat(applied.get()).isEqualTo(1);
      assertThat(legacyFences.get()).isZero();
      assertThat(proof.physicalExecutionExists(item.execution())).isTrue();
      assertThat(proof.itemImage(id)).contains("\"fence_apply_issued\": true");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void sealedDispatchRestartRecoversNeverSentButPreservesAppliedThenLost(boolean appliedThenLost)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      long deadline = transferDeadline();
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            if (appliedThenLost) {
              proof
                  .capacity(proof.sql)
                  .forTransferBudget(budget)
                  .fenceForTransfer(item, dispatch, deadline);
              assertThat(proof.physicalExecutionExists(item.execution())).isTrue();
              proof.losePhysicalExecution(item.execution());
            } else {
              var finalOwner =
                  new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      proof.redis,
                      proof.scripts,
                      proof.clock,
                      proof.tags.withCapacityExecutionDsl(budget.sql(proof.sql)),
                      () ->
                          CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                              proof.redis, budget),
                      budget::remainingMillis,
                      budget::awaitAsyncClose);
              var prepared =
                  finalOwner.prepareTransferReceipt(
                      item.execution(), item.candidate(), item.assignment(), dispatch, deadline);
              dispatch.seal(prepared);
              assertThat(dispatch.sealed()).isTrue();
              assertThat(
                      proof
                          .sql
                          .fetchSingle(
                              "SELECT fence_prepare_seal"
                                  + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                              id)
                          .get(0, UUID.class))
                  .isEqualTo(dispatch.sealedNonce());
            }
            return null;
          });
      String retained = proof.itemImage(id);
      if (!appliedThenLost) {
        assertThat(retained).contains("\"fence_apply_issued\": false");
        assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
      }
      proof.recreateTransferOwners();
      if (appliedThenLost) {
        var receipts = new java.util.concurrent.CopyOnWriteArrayList<ReceiptAction>();
        var legacyFenceSubmissions = new AtomicInteger();
        var observedRedis =
            recordingTransferRedis(
                proof.redis,
                (action, cutoff) -> receipts.add(action),
                legacyFenceSubmissions::incrementAndGet);
        var recreatedCapacity =
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
        assertThatThrownBy(() -> proof.fence(item, recreatedCapacity))
            .isInstanceOf(IllegalStateException.class);
        assertThat(receipts).containsExactly(ReceiptAction.READ_PREPARED, ReceiptAction.OBSERVE);
        assertThat(legacyFenceSubmissions).hasValue(0);
        assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
        assertThat(proof.itemImage(id)).isEqualTo(retained);
      } else {
        var applySubmissions = new AtomicInteger();
        var legacyFenceSubmissions = new AtomicInteger();
        var observedRedis =
            recordingTransferRedis(
                proof.redis,
                (action, cutoff) -> {
                  if (action == ReceiptAction.APPLY) applySubmissions.incrementAndGet();
                },
                legacyFenceSubmissions::incrementAndGet);
        var recreatedCapacity =
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
        proof.fence(item, recreatedCapacity);
        assertThat(applySubmissions).hasValue(1);
        assertThat(legacyFenceSubmissions).hasValue(0);
        assertThat(proof.physicalExecutionExists(item.execution())).isTrue();
        assertThat(proof.itemImage(id)).doesNotContain("\"fence_readback\": null");
      }
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void successorAdvanceRetainsExactExistingPhysicalFenceWithoutAnotherApply() throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), proof.clock);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      assertThat(proof.authorizeAccountSend(proof.execution))
          .isEqualTo(SendDisposition.AUTHORIZE_NEW);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");

      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      var predecessor = proof.transfers.readCurrent(id, item.ordinal());
      String originalExecutions = proof.originalImage();
      var actions = new java.util.concurrent.ConcurrentLinkedQueue<ReceiptAction>();
      var legacyFences = new AtomicInteger();
      var observedRedis =
          recordingTransferRedis(
              proof.redis, (action, cutoff) -> actions.add(action), legacyFences::incrementAndGet);
      var capacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      var dispatchId = new AtomicReference<UUID>();
      long initialDeadline = transferDeadline();
      var physical =
          proof.transfers.within(
              initialDeadline,
              budget -> {
                var before =
                    proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
                var dispatch = proof.transfers.fenceDispatch(item, before);
                dispatchId.set(dispatch.receiptId());
                // End the successful physical owner operation before the separate durable
                // retention step. The normal Redis and SQL owners create all evidence.
                return capacity
                    .forTransferBudget(budget)
                    .fenceForTransfer(item, dispatch, initialDeadline);
              });
      UUID originalDispatch = dispatchId.get();
      assertThat(originalDispatch).isNotNull();
      assertThat(physical.provesDispatchEnded(originalDispatch)).isTrue();
      assertThat(proof.physicalExecutionState(proof.execution)).isEqualTo("FENCED_INDETERMINATE");
      assertThat(proof.itemImage(id))
          .contains(
              originalDispatch.toString(),
              "\"fence_apply_issued\": true",
              "\"fence_readback\": null");
      assertThat(actions.stream().filter(action -> action == ReceiptAction.APPLY).count())
          .isEqualTo(1);
      assertThat(legacyFences).hasValue(0);
      actions.clear();

      proof.recreateTransferOwners();
      var successor =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql, proof.clock, proof.transfers, capacity, proof.receiver);
      var leases =
          new CanonicalGameplayRegionLeaseRedisOwner(
              proof.redis, proof.coordinationUri, proof.scripts);
      var original = proof.region.installation();
      leases.renew(original.grant, Duration.ofMillis(100));
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        org.awaitility.Awaitility.await()
            .atMost(Duration.ofSeconds(5))
            .until(() -> connection.sync().pttl(ascii(original.grant.key())) == -2L);
      }
      var identity =
          new RuntimeIdentity(
              "game-session-service",
              "retained-receipt-resume",
              "localhost",
              proof.clock.instant(),
              "test",
              "test",
              "controlled-test-image");
      var grant =
          leases.acquire(proof.scope, proof.prior.regionEpoch(), Duration.ofSeconds(30), identity);
      leases.requireGrantScope(grant, proof.scope, proof.prior.regionEpoch(), identity);
      leases.verifyInitializedTimeline(grant, original.preparation);
      leases.requireCurrent(grant);
      assertThat(
              successor.advanceWithSuccessorGrant(
                  proof.scope,
                  proof.prior,
                  OperationDeadline.start(proof.clock, transferDeadline()),
                  budget -> proof.requireCalibrationGrant(leases, grant, budget)))
          .isEqualTo(id);

      assertThat(actions).isNotEmpty().contains(ReceiptAction.OBSERVE);
      assertThat(actions).doesNotContain(ReceiptAction.PREPARE, ReceiptAction.APPLY);
      assertThat(legacyFences).hasValue(0);
      var retained =
          proof.sql.fetchSingle(
              "SELECT execution_digest, fence_dispatch_id, fence_apply_issued, fence_readback,"
                  + " verified_round FROM game_session_region_owner_transfer_item"
                  + " WHERE transfer_id=? AND target_ordinal=?",
              id,
              item.ordinal());
      assertThat(retained.get("execution_digest", String.class))
          .isEqualTo(proof.execution.digest());
      assertThat(retained.get("fence_dispatch_id", UUID.class)).isEqualTo(originalDispatch);
      assertThat(retained.get("fence_apply_issued", Boolean.class)).isTrue();
      assertThat(retained.get("fence_readback", byte[].class))
          .isEqualTo(physical.canonicalReadback());
      assertThat(retained.get("verified_round", UUID.class)).isNotNull();
      assertThat(proof.transfers.readCurrent(id, item.ordinal())).isEqualTo(predecessor);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.originalImage()).isEqualTo(originalExecutions);
      assertThat(proof.physicalExecutionState(proof.execution)).isEqualTo("FENCED_INDETERMINATE");
    }
  }

  @Test
  void recreatedOwnerObservesAppliedReceiptBeforeRetainingItsExactFence() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      long deadline = transferDeadline();
      var item =
          proof.transfers.within(deadline, ignored -> proof.transfers.capture(id).getFirst());
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            proof
                .capacity(proof.sql)
                .forTransferBudget(budget)
                .fenceForTransfer(item, dispatch, deadline);
            return null;
          });
      assertThat(proof.itemImage(id))
          .contains("\"fence_apply_issued\": true", "\"fence_readback\": null");
      proof.recreateTransferOwners();
      var completed =
          List.of(
              new java.util.concurrent.CompletableFuture<ReceiptAction>(),
              new java.util.concurrent.CompletableFuture<ReceiptAction>());
      var commands = new java.util.concurrent.atomic.AtomicInteger();
      var observedRedis = org.mockito.Mockito.mock(io.lettuce.core.RedisClient.class);
      org.mockito.Mockito.when(observedRedis.connect(ByteArrayCodec.INSTANCE))
          .thenAnswer(ignored ->
              observingReceiptConnection(
                  proof.redis.connect(ByteArrayCodec.INSTANCE),
                  completed,
                  commands,
                  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                      .CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED));
      var recovered =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
      long recoveryDeadline = transferDeadline();
      proof.transfers.within(
          recoveryDeadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            var actual =
                recovered
                    .forTransferBudget(budget)
                    .fenceForTransfer(item, dispatch, recoveryDeadline);
            var after = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            proof.transfers.retainFence(item, actual, before, after);
            return null;
          });
      for (var observed : completed) {
        assertThat(observed.get(2, java.util.concurrent.TimeUnit.SECONDS))
            .isEqualTo(ReceiptAction.OBSERVE);
      }
      assertThat(commands.get()).isEqualTo(2);
      assertThat(proof.itemImage(id)).doesNotContain("\"fence_readback\": null");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);

      var scriptLoads = new AtomicInteger();
      var observations = new AtomicInteger();
      var setup =
          new CommandListener() {
            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              if (event.getCommand().getType() == CommandType.SCRIPT) scriptLoads.incrementAndGet();
              if (event.getCommand().getType() == CommandType.EVALSHA)
                observations.incrementAndGet();
            }
          };
      proof.redis.addListener(setup);
      try {
        long readbackDeadline = transferDeadline();
        proof.transfers.within(
            readbackDeadline,
            budget ->
                proof
                    .capacity(proof.sql)
                    .forTransferBudget(budget)
                    .withTransferReadback(reader -> {
                      reader.readTransferFence(item, readbackDeadline);
                      reader.readTransferFence(item, readbackDeadline);
                      return null;
                    }));
        // Lettuce wakes the caller just before it reports the command to listeners.
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(observations).hasValue(2));
      } finally {
        proof.redis.removeListener(setup);
      }
      assertThat(scriptLoads).hasValue(1);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void indeterminateFenceObservationCannotQualifyAnotherOrLegacyDispatch(boolean legacyMarker)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      long deadline = transferDeadline();
      var item =
          proof.transfers.within(deadline, ignored -> proof.transfers.capture(id).getFirst());
      // Apply the exact physical fence while leaving its first SQL readback unrecorded.
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            proof
                .capacity(proof.sql)
                .forTransferBudget(budget)
                .fenceForTransfer(item, dispatch, deadline);
            return null;
          });

      var retained =
          proof.sql.fetchSingle(
              "SELECT fence_dispatch_id,fence_apply_issued,fence_readback FROM"
                  + " game_session_region_owner_transfer_item WHERE transfer_id=? AND target_ordinal=?",
              id,
              item.ordinal());
      UUID storedDispatch = retained.get("fence_dispatch_id", UUID.class);
      assertThat(storedDispatch).isNotNull();
      assertThat(retained.get("fence_apply_issued", Boolean.class)).isTrue();
      assertThat(retained.get("fence_readback", byte[].class)).isNull();
      proof.recreateTransferOwners();

      String redisKey =
          "session:game:capacity-execution:{"
              + item.assignment().tenantGameplayTag()
              + "}:"
              + item.execution().request().admissionAttemptId();
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        byte[] key = redisKey.getBytes(StandardCharsets.UTF_8);
        if (legacyMarker) {
          connection.sync().hdel(key, ascii("fenceDispatchId"));
        } else {
          UUID otherDispatch = UUID.randomUUID();
          assertThat(otherDispatch).isNotEqualTo(storedDispatch);
          connection.sync().hset(key, ascii("fenceDispatchId"), ascii(otherDispatch.toString()));
        }

        long outcome =
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    proof.redis, proof.scripts, proof.clock, proof.tags)
                .fenceCapacityExecutionOnce(
                    item.execution(),
                    item.candidate(),
                    item.assignment(),
                    storedDispatch,
                    transferDeadline());
        // Only this exact dispatch's own four-field marker is its completed outcome.
        assertThat(outcome).isEqualTo(-1L);

        assertThatThrownBy(() -> proof.fence(item)).isInstanceOf(IllegalStateException.class);
        var after =
            proof.sql.fetchSingle(
                "SELECT fence_dispatch_id,fence_readback FROM"
                    + " game_session_region_owner_transfer_item"
                    + " WHERE transfer_id=? AND target_ordinal=?",
                id,
                item.ordinal());
        assertThat(after.get("fence_dispatch_id", UUID.class)).isEqualTo(storedDispatch);
        assertThat(after.get("fence_readback", byte[].class)).isNull();
        assertThat(proof.transfers.readCurrent(id, item.ordinal()).controlState())
            .isEqualTo("FROZEN");
        assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      }
    }
  }

  private enum ReceiptAction {
    PREPARE,
    READ_PREPARED,
    APPLY,
    OBSERVE
  }

  @SuppressWarnings("unchecked")
  private static io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>
      observingReceiptConnection(
          io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]> real,
          List<java.util.concurrent.CompletableFuture<ReceiptAction>> completed,
          java.util.concurrent.atomic.AtomicInteger commands,
          long expectedCode) {
    var actual = real.async();
    var observed =
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.api.async.RedisAsyncCommands.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.api.async.RedisAsyncCommands.class},
            (proxy, method, arguments) -> {
              var values = transferSubmissionArguments(method, arguments);
              if (values != null && isLegacyFence(values)) {
                throw new AssertionError("Forward recovery submitted a legacy FENCE");
              }
              if (values == null || values.length != 9) {
                return invokeRedis(actual, method, arguments);
              }
              // Do not stringify, retain, or render any argument; classify only the action.
              ReceiptAction action = null;
              for (var candidate : ReceiptAction.values()) {
                if (java.util.Arrays.equals(values[0], ascii(candidate.name()))) action = candidate;
              }
              // The exact preparation probe is read-only, not a terminal observation.
              if (action == ReceiptAction.READ_PREPARED) {
                return invokeRedis(actual, method, arguments);
              }
              int index = commands.getAndIncrement();
              if (action != ReceiptAction.OBSERVE || index >= completed.size()) {
                throw new AssertionError(
                    "Expected an original or post-retention read-only OBSERVE");
              }
              var outcome = completed.get(index);
              var result = (io.lettuce.core.RedisFuture<?>) invokeRedis(actual, method, arguments);
              boolean committed =
                  expectedCode
                      == CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                          .CAPACITY_EXECUTION_COMMITTED_OBSERVED;
              result.whenComplete((value, failure) -> {
                if (failure == null
                    && value instanceof List<?> row
                    && row.size() == (committed ? 4 : 3)
                    && (!committed || row.get(3) instanceof byte[] metadata && metadata.length > 0)
                    && Long.valueOf(expectedCode).equals(row.get(0))
                    && row.get(2) instanceof byte[] state
                    && java.util.Arrays.equals(ascii("APPLIED"), state)) {
                  outcome.complete(ReceiptAction.OBSERVE);
                } else {
                  outcome.completeExceptionally(
                      new AssertionError("Redis did not complete the exact terminal observation"));
                }
              });
              return result;
            });
    return (io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>)
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.api.StatefulRedisConnection.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.api.StatefulRedisConnection.class},
            (proxy, method, arguments) ->
                "async".equals(method.getName()) ? observed : invokeRedis(real, method, arguments));
  }

  private static Object invokeRedis(Object receiver, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(receiver, args);
    } catch (java.lang.reflect.InvocationTargetException failure) {
      throw failure.getCause();
    }
  }

  @Override
  boolean usesForkDatabaseForTransfers() {
    return true;
  }

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,134217728", "128,1048576"})
  void chargedAbsentExecutionCanStillBeFencedWhenEitherBudgetDimensionIsFull(
      int maximumRecords, long maximumBindingBytes) throws Exception {
    try (var proof = withCapacityBudget(maximumRecords, maximumBindingBytes)) {
      proof.seedUndeliveredDispatch(proof.execution);
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE"
                          + " tenant_id=?",
                      proof.admission.candidate().bindingIdentity().tenantId())
                  .get(0, Long.class))
          .isEqualTo(1L);

      UUID transferId = proof.begin();
      assertThat(proof.captureAndFence(transferId)).hasSize(1);
      assertThat(proof.physicalExecutionExists(proof.execution)).isTrue();
      assertThat(proof.executionState(proof.execution)).isEqualTo("INSTALL_DISPATCHED");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE"
                          + " tenant_id=?",
                      proof.admission.candidate().bindingIdentity().tenantId())
                  .get(0, Long.class))
          .isEqualTo(1L);
    }
  }

  @Test
  void unsentChargeCanBeReleasedButPossibleSendNeedsExactAccountDenial() throws Exception {
    try (var proof = new TransferSqlProof()) {
      var execution = proof.execution;
      UUID attemptId = execution.request().admissionAttemptId();
      String chargeIdentityQuery =
          "SELECT (to_jsonb(c) - 'account_send_state' - 'account_unsent_released_at'"
              + " - 'account_denial_id' - 'account_denial_kind')::text"
              + " FROM game_session_capacity_evidence_charge c WHERE admission_attempt_id=?";
      String retainedIdentity =
          proof.sql.fetchSingle(chargeIdentityQuery, attemptId).get(0, String.class);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      attemptId)
                  .get(0, String.class))
          .isEqualTo("UNCLAIMED");

      // Controlled SQL proof of the owner-recorded no-send transition; no Account RPC occurs.
      assertThat(
              proof.sql.execute(
                  "UPDATE game_session_capacity_evidence_charge"
                      + " SET account_send_state='RELEASED_UNSENT'"
                      + " WHERE admission_attempt_id=? AND account_send_state='UNCLAIMED'",
                  attemptId))
          .isEqualTo(1);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state,account_unsent_released_at"
                          + " FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      attemptId)
                  .intoMap())
          .containsEntry("account_send_state", "RELEASED_UNSENT")
          .satisfies(row -> assertThat(row.get("account_unsent_released_at")).isNotNull());
      assertThat(proof.sql.fetchSingle(chargeIdentityQuery, attemptId).get(0, String.class))
          .isEqualTo(retainedIdentity);
      assertThat(proof.physicalExecutionExists(execution)).isFalse();

      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              execution.selectedOwnerId(), execution.selectedOwnerFence());
      assertThat(
              proof
                  .capacity(proof.sql)
                  .authorizeAccountSend(
                      proof.admission, execution.request(), selected, transferDeadline()))
          .isEqualTo(
              net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
                  .AUTHORIZE_NEW);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      attemptId)
                  .get(0, String.class))
          .isEqualTo("MAY_HAVE_SENT");

      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_capacity_evidence_charge"
                      + " SET account_send_state='RELEASED_UNSENT'"
                      + " WHERE admission_attempt_id=?",
                  attemptId))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Invalid capacity evidence send transition");
              });
      assertThat(proof.sql.fetchSingle(chargeIdentityQuery, attemptId).get(0, String.class))
          .isEqualTo(retainedIdentity);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state,account_denial_id,account_denial_kind"
                          + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                      attemptId)
                  .intoMap())
          .containsEntry("account_send_state", "MAY_HAVE_SENT")
          .containsEntry("account_denial_id", null)
          .containsEntry("account_denial_kind", null);

      UUID exactDenial = UUID.randomUUID();
      proof.settle(execution, exactDenial);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state,account_denial_id,account_denial_kind"
                          + " FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      attemptId)
                  .intoMap())
          .containsEntry("account_send_state", "MAY_HAVE_SENT")
          .containsEntry("account_denial_id", exactDenial)
          .containsEntry("account_denial_kind", "CAPACITY_QUOTA_EXCEEDED");
      assertThat(proof.sql.fetchSingle(chargeIdentityQuery, attemptId).get(0, String.class))
          .isEqualTo(retainedIdentity);
    }
  }

  @Test
  void freshPrechargeReclaimsOneExpiredUnclaimedSlotWithoutTouchingAccount() throws Exception {
    try (var proof =
        new TransferSqlProof(
            2,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      var secondOrigin = proof.newIndependentControlledOriginExecution();
      var first = proof.newControlledExecution(Duration.ofSeconds(5));
      var shortObservation =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(
              proof.sourceFor(secondOrigin), Clock.offset(proof.clock, Duration.ofSeconds(-10)));
      var second =
          new OriginalNewCapacityExecution(
              shortObservation.request(),
              shortObservation.reservation(),
              secondOrigin.transitionId(),
              secondOrigin.candidateDigest(),
              secondOrigin.selectedOwnerId(),
              secondOrigin.selectedOwnerFence());
      assertThat(second.transitionId()).isNotEqualTo(first.transitionId());
      assertThat(second.request().identity().requestId())
          .isNotEqualTo(first.request().identity().requestId());
      assertThat(second.request().identity().tenantId())
          .isEqualTo(first.request().identity().tenantId());
      proof.precharge(first);
      proof.precharge(second);
      UUID firstAttempt = first.request().admissionAttemptId();
      UUID secondAttempt = second.request().admissionAttemptId();
      proof.sql.fetchSingle(
          "SELECT pg_sleep(greatest(0,extract(epoch FROM max(account_send_evidence_expires_at)"
              + " - clock_timestamp()))) FROM game_session_capacity_evidence_charge"
              + " WHERE admission_attempt_id IN (?, ?)",
          firstAttempt,
          secondAttempt);
      String chargeRows =
          "SELECT account_send_state, account_denial_id, account_unsent_released_at,"
              + " account_send_evidence_expires_at <= clock_timestamp() AS expired,"
              + " (to_jsonb(c) - 'account_send_state' - 'account_unsent_released_at')::text AS body"
              + " FROM game_session_capacity_evidence_charge c"
              + " WHERE admission_attempt_id IN (?, ?) ORDER BY admission_attempt_id";
      var before = proof.sql.fetch(chargeRows, firstAttempt, secondAttempt).intoMaps();
      assertThat(before)
          .hasSize(2)
          .allSatisfy(row ->
              assertThat(row)
                  .containsEntry("expired", true)
                  .containsEntry("account_send_state", "UNCLAIMED")
                  .containsEntry("account_denial_id", null)
                  .containsEntry("account_unsent_released_at", null));

      var mismatched = proof.newMismatchedRequestExecution();
      assertThatThrownBy(() -> proof.precharge(mismatched))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");
      assertThat(proof.sql.fetch(chargeRows, firstAttempt, secondAttempt).intoMaps())
          .isEqualTo(before);

      var fresh = proof.newIndependentControlledOriginExecution();
      assertThat(fresh.request().identity().requestId())
          .isNotIn(first.request().identity().requestId(), second.request().identity().requestId());
      assertThat(fresh.transitionId()).isNotIn(first.transitionId(), second.transitionId());
      assertThat(fresh.request().identity().tenantId())
          .isEqualTo(first.request().identity().tenantId());
      proof.precharge(fresh);
      var after = proof.sql.fetch(chargeRows, firstAttempt, secondAttempt).intoMaps();
      assertThat(after)
          .extracting(row -> row.get("account_send_state"))
          .containsExactlyInAnyOrder("RELEASED_UNSENT", "UNCLAIMED");
      assertThat(after)
          .allSatisfy(row -> {
            assertThat(row.get("account_denial_id")).isNull();
            if ("RELEASED_UNSENT".equals(row.get("account_send_state"))) {
              assertThat(row.get("account_unsent_released_at")).isNotNull();
            } else {
              assertThat(row.get("account_unsent_released_at")).isNull();
            }
          });
      assertThat(after)
          .extracting(row -> row.get("body"))
          .containsExactly(before.get(0).get("body"), before.get(1).get("body"));
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT account_send_state FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      fresh.request().admissionAttemptId())
                  .get(0, String.class))
          .isEqualTo("UNCLAIMED");
      assertThat(proof.physicalExecutionExists(first)).isFalse();
      assertThat(proof.physicalExecutionExists(second)).isFalse();
      assertThat(proof.physicalExecutionExists(fresh)).isFalse();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void expiredAccountAbortReleasesOnlyProvenUnsentCapacity(boolean accountSendWasAuthorized)
      throws Exception {
    try (var proof = new TransferSqlProof(Duration.ofSeconds(10))) {
      var original = proof.execution;
      if (accountSendWasAuthorized) {
        assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      }
      var ownerBeforeAbort = proof.currentOwner();
      String retainedChargeIdentity =
          proof
              .sql
              .fetchSingle(
                  "SELECT (to_jsonb(c) - 'account_send_state' - 'account_unsent_released_at'"
                      + " - 'account_denial_id' - 'account_denial_kind')::text"
                      + " FROM game_session_capacity_evidence_charge c"
                      + " WHERE admission_attempt_id=?",
                  original.request().admissionAttemptId())
              .get(0, String.class);

      proof.sql.fetchSingle(
          "SELECT pg_sleep(greatest(0,extract(epoch FROM account_send_evidence_expires_at"
              + " - clock_timestamp()))) FROM game_session_capacity_evidence_charge"
              + " WHERE admission_attempt_id=?",
          original.request().admissionAttemptId());

      if (accountSendWasAuthorized) {
        assertThatThrownBy(() -> proof.fixture.recordOriginalAccountAbort())
            .hasMessageContaining("waits for its undispatched capacity charge to settle");
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT account_send_state,account_denial_id,account_unsent_released_at"
                            + " FROM game_session_capacity_evidence_charge"
                            + " WHERE admission_attempt_id=?",
                        original.request().admissionAttemptId())
                    .intoMap())
            .containsEntry("account_send_state", "MAY_HAVE_SENT")
            .containsEntry("account_denial_id", null)
            .containsEntry("account_unsent_released_at", null);
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT status FROM game_session_canonical_binding_transition"
                            + " WHERE transition_id=?",
                        original.transitionId())
                    .get(0, String.class))
            .isEqualTo("PROVISIONAL");
      } else {
        assertThat(proof.fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT account_send_state,account_denial_id,account_unsent_released_at"
                            + " FROM game_session_capacity_evidence_charge"
                            + " WHERE admission_attempt_id=?",
                        original.request().admissionAttemptId())
                    .intoMap())
            .containsEntry("account_send_state", "RELEASED_UNSENT")
            .containsEntry("account_denial_id", null)
            .satisfies(row -> assertThat(row.get("account_unsent_released_at")).isNotNull());
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT status FROM game_session_canonical_binding_transition"
                            + " WHERE transition_id=?",
                        original.transitionId())
                    .get(0, String.class))
            .isEqualTo("ABORTED");
      }

      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT (to_jsonb(c) - 'account_send_state' - 'account_unsent_released_at'"
                          + " - 'account_denial_id' - 'account_denial_kind')::text"
                          + " FROM game_session_capacity_evidence_charge c"
                          + " WHERE admission_attempt_id=?",
                      original.request().admissionAttemptId())
                  .get(0, String.class))
          .isEqualTo(retainedChargeIdentity);
      assertThat(proof.currentOwner()).isEqualTo(ownerBeforeAbort);
    }
  }

  @Test
  void exactAccountAbortRetrySettlesTheOriginalUnclaimedChargeAfterExpiry() throws Exception {
    try (var proof =
        new TransferSqlProof(
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      var repository = new CanonicalGameplayBindingInventoryRepository(proof.sql);
      UUID transitionId = proof.execution.transitionId();
      UUID cleanupId = UUID.randomUUID();
      String credential = "controlled-initial-gsa";
      var original = repository.readFirstNewAdmissionAbortRetrySource(transitionId);
      var lease = original.originalDecision().leaseEvidence();
      byte[] leaseBytes = lease.canonicalJson().getBytes(StandardCharsets.UTF_8);
      var accountResult = mock(AccountGameplayAdmissionLeaseGrpcCodec.OperationEvidence.class);
      org.mockito.Mockito.when(accountResult.originalLeaseEvidence()).thenReturn(lease);
      org.mockito.Mockito.when(accountResult.state())
          .thenReturn(AccountGameplayAdmissionLeaseGrpcCodec.State.ABORTED);
      org.mockito.Mockito.when(accountResult.bindingDecisionId()).thenReturn(transitionId);
      org.mockito.Mockito.when(accountResult.matchesAbortTransition(transitionId)).thenReturn(true);
      org.mockito.Mockito.when(accountResult.orphanCleanupId()).thenReturn(cleanupId);
      var account = mock(AccountGameplayAdmissionLeaseClient.class);
      org.mockito.Mockito.when(account.abort(credential, leaseBytes, transitionId))
          .thenReturn(accountResult);
      var owner = new CanonicalGameplayAdmissionAbortOwner(repository, account);
      var charge = proof.newControlledExecution(Duration.ofSeconds(10));
      proof.precharge(charge);
      UUID attemptId = charge.request().admissionAttemptId();
      String chargeStateQuery =
          "SELECT account_send_state, account_unsent_released_at, account_denial_id"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";

      assertThatThrownBy(() -> owner.abortFirstNew(transitionId, credential))
          .hasMessageContaining("waits for its undispatched capacity charge to settle");
      org.mockito.Mockito.verify(account).abort(credential, leaseBytes, transitionId);
      assertThat(proof.sql.fetchSingle(chargeStateQuery, attemptId).intoMap())
          .containsEntry("account_send_state", "UNCLAIMED")
          .containsEntry("account_unsent_released_at", null);
      assertThat(repository.readFirstNewAdmissionAbortRetrySource(transitionId).isAccountAborted())
          .isFalse();

      proof.sql.fetchSingle(
          "SELECT pg_sleep(greatest(0,extract(epoch FROM account_send_evidence_expires_at"
              + " - clock_timestamp()))) FROM game_session_capacity_evidence_charge"
              + " WHERE admission_attempt_id=?",
          attemptId);

      var retry = owner.abortFirstNew(transitionId, credential);
      org.mockito.Mockito.verify(account, org.mockito.Mockito.times(2))
          .abort(credential, leaseBytes, transitionId);
      assertThat(retry.accountOperation()).isSameAs(accountResult);
      assertThat(retry.orphanCleanupId()).isEqualTo(cleanupId);
      var retained = repository.readFirstNewAdmissionAbortRetrySource(transitionId);
      assertThat(retained.isAccountAborted()).isTrue();
      assertThat(retained.orphanCleanupId()).isEqualTo(cleanupId);
      assertThat(proof.sql.fetchSingle(chargeStateQuery, attemptId).intoMap())
          .containsEntry("account_send_state", "RELEASED_UNSENT")
          .containsEntry("account_denial_id", null)
          .satisfies(row -> assertThat(row.get("account_unsent_released_at")).isNotNull());
    }
  }

  @Test
  void authorizationThatCrossesExpiryRetainsTerminatedUnclaimedCharge() throws Exception {
    try (var proof =
            new TransferSqlProof(
                TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
                TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
                TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
                TransferSqlProof.InitialCharge.DEFERRED);
        var lock =
            java.sql.DriverManager.getConnection(
                proof.fixture.databaseSettings().url(),
                proof.fixture.databaseSettings().username(),
                proof.fixture.databaseSettings().password());
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      lock.setSchema(proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class));
      lock.setAutoCommit(false);
      var lockSql = DSL.using(lock, proof.sql.dialect());
      var original = proof.newControlledExecution(Duration.ofSeconds(10));
      UUID attemptId = original.request().admissionAttemptId();
      proof.precharge(original);
      var expiry =
          proof
              .sql
              .fetchSingle(
                  "SELECT account_send_evidence_expires_at FROM game_session_capacity_evidence_charge"
                      + " WHERE admission_attempt_id=?",
                  attemptId)
              .get(0, java.time.OffsetDateTime.class);
      var workerSql = boundedWorkerSql(proof);
      var scope = proof.scope;
      lockSql.fetchSingle(
          "SELECT 1 FROM game_session_region_runtime_status"
              + " WHERE tenant_id=? AND game_instance_id=? AND region_id=? FOR UPDATE",
          scope.tenantId(),
          scope.gameInstanceId(),
          scope.regionId());
      int blocker = lockSql.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      Future<String> claim;
      try {
        claim =
            worker.submit(() ->
                workerSql
                    .fetchSingle(
                        "UPDATE game_session_capacity_evidence_charge SET account_send_state='MAY_HAVE_SENT'"
                            + " WHERE admission_attempt_id=? AND account_send_state='UNCLAIMED'"
                            + " RETURNING account_send_state",
                        attemptId)
                    .get(0, String.class));
        org.awaitility.Awaitility.await()
            .atMost(Duration.ofSeconds(3))
            .until(() ->
                lockSql
                    .fetchSingle(
                        "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted"
                            + " AND waitstart < ?::timestamptz"
                            + " AND ? = ANY(pg_blocking_pids(pid)))",
                        expiry,
                        blocker)
                    .get(0, Boolean.class));
        lockSql.fetchSingle(
            "SELECT pg_sleep(greatest(0,extract(epoch FROM (?::timestamptz - clock_timestamp()))))",
            expiry);
      } finally {
        lock.rollback();
      }
      assertThat(claim.get(3, TimeUnit.SECONDS)).isEqualTo("RELEASED_UNSENT");
      var retained =
          proof.sql.fetchSingle(
              "SELECT account_send_state,account_unsent_released_at,account_denial_id"
                  + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
              attemptId);
      assertThat(retained.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
      assertThat(retained.get("account_unsent_released_at", java.time.OffsetDateTime.class))
          .isAfterOrEqualTo(expiry);
      assertThat(retained.get("account_denial_id")).isNull();
      assertThat(proof.physicalExecutionExists(original)).isFalse();
    }
  }

  @Test
  void expiredEarlyReleasedChargeRetainsExactExpiryWitnessBeforeRefusingSend() throws Exception {
    try (var proof =
        new TransferSqlProof(
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      var original = proof.newControlledExecution(Duration.ofSeconds(5));
      UUID attemptId = original.request().admissionAttemptId();
      proof.precharge(original);
      assertThat(
              proof.sql.execute(
                  "UPDATE game_session_capacity_evidence_charge SET account_send_state='RELEASED_UNSENT'"
                      + " WHERE admission_attempt_id=? AND account_send_state='UNCLAIMED'",
                  attemptId))
          .isEqualTo(1);
      String chargeQuery =
          "SELECT account_send_state, account_unsent_released_at, account_send_expiry_confirmed_at,"
              + " account_send_evidence_expires_at, account_denial_id, account_send_skipped_at"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      var before = proof.sql.fetchSingle(chargeQuery, attemptId);
      var expiry = before.get("account_send_evidence_expires_at", java.time.OffsetDateTime.class);
      var released = before.get("account_unsent_released_at", java.time.OffsetDateTime.class);
      assertThat(released).isBefore(expiry);
      assertThat(before.get("account_send_expiry_confirmed_at")).isNull();

      proof.sql.fetchSingle(
          "SELECT pg_sleep(greatest(0,extract(epoch FROM (?::timestamptz - clock_timestamp()))))",
          expiry);
      assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.EXPIRED_UNSENT);
      var after = proof.sql.fetchSingle(chargeQuery, attemptId);
      assertThat(after.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
      assertThat(after.get("account_unsent_released_at", java.time.OffsetDateTime.class))
          .isEqualTo(released);
      assertThat(after.get("account_send_expiry_confirmed_at", java.time.OffsetDateTime.class))
          .isAfterOrEqualTo(expiry);
      assertThat(after.get("account_denial_id")).isNull();
      assertThat(after.get("account_send_skipped_at")).isNull();
      assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.EXPIRED_UNSENT);
      assertThat(proof.sql.fetchSingle(chargeQuery, attemptId)).isEqualTo(after);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "previously released: {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void freezeRetainsExactUnsentExpiryEvidenceBeforeCompletion(boolean previouslyReleased)
      throws Exception {
    try (var proof =
        new TransferSqlProof(
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      var pending = proof.newIndependentControlledOriginExecution();
      proof.seedUndeliveredDispatch(pending);
      var original = proof.newControlledExecution(Duration.ofSeconds(5));
      UUID attemptId = original.request().admissionAttemptId();
      proof.precharge(original);
      if (previouslyReleased) {
        assertThat(
                proof.sql.execute(
                    "UPDATE game_session_capacity_evidence_charge"
                        + " SET account_send_state='RELEASED_UNSENT'"
                        + " WHERE admission_attempt_id=? AND account_send_state='UNCLAIMED'",
                    attemptId))
            .isEqualTo(1);
      }
      String chargeQuery =
          "SELECT account_send_state,account_unsent_released_at,account_send_expiry_confirmed_at,"
              + " account_send_evidence_expires_at,account_denial_id,account_send_skipped_at"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      var before = proof.sql.fetchSingle(chargeQuery, attemptId);
      var expiry = before.get("account_send_evidence_expires_at", java.time.OffsetDateTime.class);
      var earlyRelease = before.get("account_unsent_released_at", java.time.OffsetDateTime.class);
      assertThat(before.get("account_send_state", String.class))
          .isEqualTo(previouslyReleased ? "RELEASED_UNSENT" : "UNCLAIMED");
      assertThat(before.get("account_send_expiry_confirmed_at")).isNull();
      if (previouslyReleased) {
        assertThat(earlyRelease).isBefore(expiry);
      } else {
        assertThat(earlyRelease).isNull();
      }

      proof.sql.fetchSingle(
          "SELECT pg_sleep(greatest(0,extract(epoch FROM account_send_evidence_expires_at"
              + " - clock_timestamp()))) FROM game_session_capacity_evidence_charge"
              + " WHERE admission_attempt_id=?",
          attemptId);
      String unsettled = "SELECT gs_region_has_unsettled_capacity_charge(?, ?, ?)";
      var scope = proof.scope;
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      unsettled, scope.tenantId(), scope.gameInstanceId(), scope.regionId())
                  .get(0, Boolean.class))
          .as("elapsed wall time alone does not qualify completion")
          .isTrue();

      try (var lock =
          java.sql.DriverManager.getConnection(
              proof.fixture.databaseSettings().url(),
              proof.fixture.databaseSettings().username(),
              proof.fixture.databaseSettings().password())) {
        lock.setSchema(proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class));
        lock.setAutoCommit(false);
        var lockingSql = DSL.using(lock, proof.sql.dialect());
        lockingSql.execute("SET LOCAL lock_timeout = '2s'");
        lockingSql.fetchSingle(
            "SELECT admission_attempt_id FROM game_session_capacity_evidence_charge"
                + " WHERE admission_attempt_id=? FOR UPDATE",
            attemptId);
        assertThatThrownBy(proof::begin)
            .hasMessageContaining("Undispatched capacity charge blocks region transfer freeze");
        assertThat(proof.sql.fetchSingle(chargeQuery, attemptId)).isEqualTo(before);
        lock.rollback();
      }

      UUID transferId = proof.begin();
      var after = proof.sql.fetchSingle(chargeQuery, attemptId);
      var released = after.get("account_unsent_released_at", java.time.OffsetDateTime.class);
      var confirmed = after.get("account_send_expiry_confirmed_at", java.time.OffsetDateTime.class);
      assertThat(after.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
      assertThat(after.get("account_denial_id")).isNull();
      assertThat(after.get("account_send_skipped_at")).isNull();
      if (previouslyReleased) {
        assertThat(released).isEqualTo(earlyRelease);
        assertThat(confirmed).isAfterOrEqualTo(expiry);
      } else {
        assertThat(released).isAfterOrEqualTo(expiry);
      }
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      unsettled, scope.tenantId(), scope.gameInstanceId(), scope.regionId())
                  .get(0, Boolean.class))
          .isFalse();
      assertThat(proof.captureAndFence(transferId)).hasSize(1);
      assertThat(proof.physicalExecutionExists(original)).isFalse();
      proof.verifyPage(transferId);
      boolean verificationComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(transferId));
      assertThat(verificationComplete).isTrue();

      var installed = proof.rawCompleteAndInstall(transferId, "expiry-successor", "e".repeat(64));
      assertThat(installed.ownerInstanceId()).isEqualTo("expiry-successor");
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(proof.sql.fetchSingle(chargeQuery, attemptId).intoMap())
          .isEqualTo(after.intoMap());
    }
  }

  @Test
  void terminalSkippedSendFreesTheRegionAndItsLastTenantCapacitySlot() throws Exception {
    try (var proof =
        new TransferSqlProof(1, 1_048_576L, 3, TransferSqlProof.InitialCharge.DEFERRED)) {
      var later = proof.newIndependentControlledOriginExecution();
      var original = proof.newControlledExecution();
      proof.precharge(original);
      assertThatThrownBy(() -> proof.precharge(later)).isInstanceOf(IllegalStateException.class);
      assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      String unsettled =
          "WITH region_state AS MATERIALIZED ("
              + "SELECT gs_region_has_unsettled_capacity_charge(?, ?, ?) AS unsettled)"
              + " SELECT unsettled, clock_timestamp() < (SELECT account_send_evidence_expires_at"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?)"
              + " AS before_original_expiry FROM region_state";
      var scope = proof.scope;
      var beforeRelease =
          proof.sql.fetchSingle(
              unsettled,
              scope.tenantId(),
              scope.gameInstanceId(),
              scope.regionId(),
              original.request().admissionAttemptId());
      assertThat(beforeRelease.get("unsettled", Boolean.class)).isTrue();
      assertThat(beforeRelease.get("before_original_expiry", Boolean.class))
          .as("the exact skipped charge is still strictly before its original expiry")
          .isTrue();
      var assignment = proof.tags.assignmentForTransition(original.transitionId());
      proof.sql.transaction(configuration ->
          CanonicalGameplayCapacityEvidenceBudget.settleSkippedSend(
              DSL.using(configuration),
              original.request(),
              original.candidateDigest(),
              new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                  original.selectedOwnerId(), original.selectedOwnerFence()),
              assignment.tenantGameplayTag()));
      var afterRelease =
          proof.sql.fetchSingle(
              unsettled,
              scope.tenantId(),
              scope.gameInstanceId(),
              scope.regionId(),
              original.request().admissionAttemptId());
      assertThat(afterRelease.get("unsettled", Boolean.class)).isFalse();
      assertThat(afterRelease.get("before_original_expiry", Boolean.class))
          .as("settlement clears the exact charge before its original expiry")
          .isTrue();
      String charge =
          "SELECT * FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      var released = proof.sql.fetchSingle(charge, original.request().admissionAttemptId());
      assertThat(released.get("account_send_state", String.class)).isEqualTo("RELEASED_UNSENT");
      assertThat(released.get("account_send_skipped_at", java.time.OffsetDateTime.class))
          .isNotNull();
      var freshEvidence =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(
              proof.sourceFor(later), proof.clock);
      var refreshedLater =
          new OriginalNewCapacityExecution(
              freshEvidence.request(),
              freshEvidence.reservation(),
              freshEvidence.transitionId(),
              freshEvidence.candidateDigest(),
              later.selectedOwnerId(),
              later.selectedOwnerFence());
      assertThat(refreshedLater.transitionId()).isEqualTo(later.transitionId());
      assertThat(refreshedLater.request().admissionAttemptId())
          .isNotEqualTo(later.request().admissionAttemptId());
      assertThat(refreshedLater.request().evidence().evaluatedAt())
          .isAfter(later.request().evidence().evaluatedAt());
      proof.precharge(refreshedLater);
      assertThat(
              proof
                  .sql
                  .fetchSingle(charge, refreshedLater.request().admissionAttemptId())
                  .get("account_send_state", String.class))
          .isEqualTo("UNCLAIMED");
      assertThat(proof.sql.fetchSingle(charge, original.request().admissionAttemptId()).intoMap())
          .isEqualTo(released.intoMap());
    }
  }

  @Test
  void retainedDenialReleasesTheLastSlotAndAStoredDispatchRefusesLaterDenial() throws Exception {
    try (var proof = new TransferSqlProof(1, 1_048_576L, 3)) {
      var original = proof.execution;
      assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      var later = proof.newIndependentControlledOriginExecution();
      var originalIdentity = original.request().identity();
      var laterIdentity = later.request().identity();
      assertThat(laterIdentity.tenantId()).isEqualTo(originalIdentity.tenantId());
      assertThat(laterIdentity.admissionId()).isNotEqualTo(originalIdentity.admissionId());
      assertThat(laterIdentity.requestId()).isNotEqualTo(originalIdentity.requestId());
      assertThatThrownBy(() ->
              proof.sql.execute(
                  """
                  INSERT INTO game_session_capacity_evidence_charge (
                      admission_attempt_id, tenant_id, request_id, admission_id, capacity_rearm_fence,
                      mutation_digest, candidate_digest, selected_owner_id, selected_owner_fence,
                      reserved_binding_bytes, account_send_state, account_send_evidence_expires_at)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1048576, 'UNCLAIMED', CAST(? AS timestamptz))
                  """,
                  later.request().admissionAttemptId(),
                  laterIdentity.tenantId(),
                  laterIdentity.requestId(),
                  laterIdentity.admissionId(),
                  later.request().capacityRearmFence(),
                  later.request().mutationDigest(),
                  later.candidateDigest(),
                  later.selectedOwnerId(),
                  later.selectedOwnerFence(),
                  java.time.OffsetDateTime.ofInstant(
                      later.request().evidence().expiresAt(), java.time.ZoneOffset.UTC)))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure).hasMessageContaining("Capacity evidence budget is exhausted");
                assertThat(failure.sqlState()).isEqualTo("23514");
              });
      assertThatThrownBy(() -> proof.precharge(later)).isInstanceOf(IllegalStateException.class);
      var denial = UUID.randomUUID();
      proof.settle(original, denial);
      proof.settle(original, denial);
      var replay =
          proof
              .capacity(proof.sql)
              .claimAccountSend(
                  proof.sourceFor(original),
                  original.request(),
                  new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                      original.selectedOwnerId(), original.selectedOwnerFence()),
                  transferDeadline(),
                  null);
      assertThat(replay.disposition()).isEqualTo(SendDisposition.READ_RETAINED);
      assertThat(replay.retainedDenial())
          .isEqualTo(new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denial));
      assertThatThrownBy(() -> proof.settle(original, UUID.randomUUID()))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> proof.insertExecution(original, "INSTALL_DISPATCHED", null))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Exact retained capacity evidence charge required");

      proof.seedUndeliveredDispatch(later);
      assertThatThrownBy(() -> proof.settle(later, UUID.randomUUID()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Execution custody prevents capacity evidence charge changes");
      assertThat(proof.executionState(later)).isEqualTo("INSTALL_DISPATCHED");
      assertThat(proof.executionState(original)).isNull();
      assertThat(proof.physicalExecutionExists(original)).isFalse();
    }
  }

  @Test
  void retainedDenialDoesNotAuthorizeAReplacementAttemptForTheSameOrigin() throws Exception {
    try (var proof = new TransferSqlProof(2, 2_097_152L, 3)) {
      var original = proof.execution;
      var replacement = proof.newControlledExecution();
      assertThat(replacement.request().identity()).isEqualTo(original.request().identity());
      assertThat(replacement.request().admissionAttemptId())
          .isNotEqualTo(original.request().admissionAttemptId());
      proof.settle(original, UUID.randomUUID());

      assertThatThrownBy(() -> proof.precharge(replacement))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");
      assertThat(
              proof.sql.fetchOne(
                  "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                  replacement.request().admissionAttemptId()))
          .isNull();
      proof.precharge(proof.newIndependentControlledOriginExecution());
    }
  }

  @Test
  void differentAdmissionsShareTheSameTenantByteCeiling() throws Exception {
    try (var proof = new TransferSqlProof(128, 1_048_576L, 128)) {
      var original = proof.execution;
      assertThat(proof.authorizeAccountSend(original)).isEqualTo(SendDisposition.AUTHORIZE_NEW);
      var next = proof.newIndependentControlledOriginExecution();
      assertThat(next.request().identity().admissionId())
          .isNotEqualTo(original.request().identity().admissionId());
      assertThat(next.request().identity().tenantId())
          .isEqualTo(original.request().identity().tenantId());

      assertThatThrownBy(() -> proof.precharge(next))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");

      assertThat(
              proof.sql.fetchCount(
                  DSL.table("game_session_capacity_evidence_charge"),
                  DSL.field("tenant_id", UUID.class).eq(original.request().identity().tenantId())))
          .isOne();
    }
  }

  @Test
  void retainedDenialHistoryRemainsBoundedIndependentlyOfActiveSlots() throws Exception {
    try (var proof = new TransferSqlProof(1, 1_048_576L, 2)) {
      proof.settle(proof.execution, UUID.randomUUID());
      var next = proof.newIndependentControlledOriginExecution();
      proof.precharge(next);
      proof.settle(next, UUID.randomUUID());
      assertThatThrownBy(() -> proof.precharge(proof.newIndependentControlledOriginExecution()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");
    }
  }

  @Test
  void postgresSerializesTheLastEvidenceChargeAcrossConcurrentAttempts() throws Exception {
    // The byte and retention limits can hold three charges. Only the two active slots bind.
    try (var proof = new TransferSqlProof(2, 3_145_728L, 3);
        var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      assertThat(proof.authorizeAccountSend(proof.execution))
          .isEqualTo(SendDisposition.AUTHORIZE_NEW);
      var lockProbe = proof.newIndependentControlledOriginExecution();
      var assignment =
          proof.tags.assignmentForTransition(proof.admission.candidate().bindingDecisionId());
      var selected =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
              proof.execution.selectedOwnerId(), proof.execution.selectedOwnerFence());
      java.util.function.BiConsumer<DSLContext, OriginalNewCapacityExecution> precharge =
          (tx, attempt) ->
              CanonicalGameplayCapacityEvidenceBudget.precharge(
                  tx,
                  attempt.request(),
                  attempt.candidateDigest(),
                  selected,
                  assignment.tenantGameplayTag(),
                  Clock.fixed(
                      attempt.request().evidence().evaluatedAt(), java.time.ZoneOffset.UTC));
      var winnerPid = new java.util.concurrent.CompletableFuture<Integer>();
      var allowCommit = new java.util.concurrent.CountDownLatch(1);
      var rejection = new AtomicReference<PSQLException>();
      var loserListener =
          new DefaultExecuteListener() {
            @Override
            public void exception(ExecuteContext context) {
              if (context.sqlException() instanceof PSQLException failure) {
                rejection.set(failure);
              }
            }
          };
      var workerSql = boundedWorkerSql(proof);
      var loserSql =
          DSL.using(
              workerSql.configuration().derive(new DefaultExecuteListenerProvider(loserListener)));
      var tenantBudgetPid = new java.util.concurrent.CompletableFuture<Integer>();
      var releaseTenantBudget = new java.util.concurrent.CountDownLatch(1);
      Future<?> tenantBudgetLocker =
          callers.submit(() ->
              workerSql.transaction(configuration -> {
                DSLContext tx = DSL.using(configuration);
                tx.fetchSingle(
                    "SELECT tenant_id FROM game_session_capacity_evidence_budget"
                        + " WHERE tenant_id=? FOR UPDATE",
                    assignment.tenantId());
                tenantBudgetPid.complete(
                    tx.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class));
                if (!releaseTenantBudget.await(10, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("Tenant budget row-lock probe was not released");
                }
              }));
      try {
        int blockerPid = tenantBudgetPid.get(5, TimeUnit.SECONDS);
        Future<?> tenantBudgetContender =
            callers.submit(() ->
                workerSql.transaction(configuration -> {
                  DSLContext tx = DSL.using(configuration);
                  tx.execute("SAVEPOINT tenant_budget_lock_probe");
                  precharge.accept(tx, lockProbe);
                  // Roll back the probe charge while leaving the existing race fixture unchanged.
                  tx.execute("ROLLBACK TO SAVEPOINT tenant_budget_lock_probe");
                }));
        assertDatabaseWaitsFor(proof.sql, blockerPid);
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT count(*) FROM game_session_capacity_evidence_charge"
                            + " WHERE tenant_id=?",
                        assignment.tenantId())
                    .get(0, Long.class))
            .isEqualTo(1L);
        releaseTenantBudget.countDown();
        tenantBudgetContender.get(10, TimeUnit.SECONDS);
        assertThat(
                proof
                    .sql
                    .fetchSingle(
                        "SELECT count(*) FROM game_session_capacity_evidence_charge"
                            + " WHERE tenant_id=?",
                        assignment.tenantId())
                    .get(0, Long.class))
            .isEqualTo(1L);
      } finally {
        releaseTenantBudget.countDown();
      }
      tenantBudgetLocker.get(10, TimeUnit.SECONDS);
      var first = proof.newIndependentControlledOriginExecution();
      var second = proof.newIndependentControlledOriginExecution();
      Future<?> winner =
          callers.submit(() ->
              workerSql.transaction(configuration -> {
                DSLContext tx = DSL.using(configuration);
                precharge.accept(tx, first);
                // Keep the winning charge active even if its original send window closes.
                assertThat(
                        CanonicalGameplayCapacityEvidenceBudget.authorizeAccountSend(
                                tx,
                                first.request(),
                                first.candidateDigest(),
                                selected,
                                assignment.tenantGameplayTag())
                            .disposition())
                    .isEqualTo(SendDisposition.AUTHORIZE_NEW);
                winnerPid.complete(tx.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class));
                if (!allowCommit.await(10, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("Concurrent proof commit was not released");
                }
              }));
      Future<?> loser;
      try {
        int pid = winnerPid.get(5, TimeUnit.SECONDS);
        loser =
            callers.submit(() ->
                assertThatThrownBy(() ->
                        loserSql.transaction(
                            configuration -> precharge.accept(DSL.using(configuration), second)))
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("Original NEW capacity evidence budget is unavailable"));
        assertDatabaseWaitsFor(proof.sql, pid);
        assertThat(loser.isDone()).isFalse();
      } finally {
        allowCommit.countDown();
      }
      winner.get(10, TimeUnit.SECONDS);
      loser.get(10, TimeUnit.SECONDS);
      var failure = rejection.get();
      assertThat((Throwable) failure).isNotNull();
      assertThat(failure.getSQLState()).isEqualTo("23514");
      assertThat(failure.getServerErrorMessage()).isNotNull();
      assertThat(failure.getServerErrorMessage().getMessage())
          .isEqualTo("Capacity evidence budget is exhausted");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE tenant_id=?",
                      assignment.tenantId())
                  .get(0, Long.class))
          .isEqualTo(2L);
    }
  }

  @Test
  void fullTransferItemBudgetAllowsExistingIntentToCompleteButRefusesTheNextFreeze()
      throws Exception {
    try (var proof = withTransferHistoryBudget(2, 1)) {
      proof.seedUndeliveredDispatch(proof.execution);
      String originalExecution = proof.originalImage();
      UUID id = proof.begin();
      assertThat(id).isNotNull();
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT reserved_execution_items FROM game_session_region_owner_transfer"
                          + " WHERE transfer_id=?",
                      id)
                  .get(0, Integer.class))
          .isEqualTo(1);
      assertThat(proof.itemImage(id)).isEqualTo("[]");
      assertTransferHistoryGuard(
          () -> proof.insertRawTransferItem(proof.sql, id, 1),
          "Transfer item is outside its reserved inventory");
      assertThat(proof.itemImage(id)).isEqualTo("[]");
      String frozen = proof.transferImage(id);
      proof.recreateTransferOwners();
      assertThat(proof.begin()).isEqualTo(id);
      assertThat(proof.transferImage(id)).isEqualTo(frozen);
      assertThat(proof.captureAndFence(id))
          .extracting(item -> item.execution().digest())
          .containsExactly(proof.execution.digest());
      proof.verifyPage(id);
      boolean verified =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(verified).isTrue();
      var installed = proof.install(id);
      String completed = proof.transferImage(id);
      String items = proof.itemImage(id);
      proof.recreateTransferOwners();
      assertThat(
              proof.coordinator.recoverCompleted(
                  id,
                  installed.ownerInstanceId(),
                  installed.leaseTokenCorrelation(),
                  transferDeadline()))
          .isEqualTo(installed);

      assertTransferHistoryGuard(
          () ->
              proof.coordinator.advanceWithSuccessorGrant(
                  proof.scope, installed, transferDeadline(), null, budget -> budget.check()),
          "Transfer history cannot reserve its full execution inventory");
      assertThat(
              proof
                  .sql
                  .fetch("SELECT transfer_id FROM game_session_region_owner_transfer")
                  .getValues(0, UUID.class))
          .containsExactly(id);
      assertThat(proof.transferImage(id)).isEqualTo(completed);
      assertThat(proof.itemImage(id)).isEqualTo(items);
      assertThat(proof.originalImage()).isEqualTo(originalExecution);
      assertThat(proof.currentOwner()).isEqualTo(installed);
    }
  }

  @Test
  void boundedCensusAndVerificationResumeBeyondThirtyTwoWithoutLosingAnyOriginal()
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      // Decision A: settle the fixture's undispatched precharge so the freeze may proceed.
      proof.settle(proof.execution, UUID.randomUUID());
      // Controlled reservation envelopes seed SQL custody. Each original has its own retained
      // provisional transition, candidate, bridge and request.
      List<OriginalNewCapacityExecution> originals = new ArrayList<>();
      for (int index = 0; index < 65; index++) {
        var original = proof.newIndependentControlledOriginExecution();
        originals.add(original);
        proof.seedUndeliveredDispatch(original);
      }
      UUID id = proof.begin();
      var first = proof.stageFencedPage(id);
      assertThat(first).hasSize(32);
      assertThat(first)
          .extracting(item -> item.execution().transitionId())
          .doesNotHaveDuplicates()
          .doesNotContain(proof.execution.transitionId());
      var firstExecution = first.getFirst().execution();
      var frozen =
          proof.transfers.within(
              transferDeadline(),
              ignored -> proof.transfers.frozenOriginal(firstExecution.transitionId()));
      assertThat(frozen.executionDigest()).isEqualTo(firstExecution.digest());
      assertThatThrownBy(() ->
              proof.transfers.within(
                  transferDeadline(), ignored -> proof.transfers.verificationCursor(id)))
          .isInstanceOf(IllegalStateException.class);
      proof.recreateTransferOwners();
      assertThat(proof.begin()).isEqualTo(id);
      assertThat(proof.stageFencedPage(id)).hasSize(32);
      assertThatThrownBy(() ->
              proof.transfers.within(
                  transferDeadline(), ignored -> proof.transfers.verificationCursor(id)))
          .isInstanceOf(IllegalStateException.class);
      proof.recreateTransferOwners();
      assertThat(proof.captureAndFence(id)).hasSize(1);
      assertThat(proof.captureAndFence(id)).isEmpty();

      List<String> captured = new ArrayList<>();
      long cursor = -1;
      for (int size : List.of(32, 32, 1)) {
        long after = cursor;
        var page =
            proof.transfers.within(transferDeadline(), ignored -> proof.transfers.page(id, after));
        assertThat(page).hasSize(size);
        captured.addAll(page.stream().map(item -> item.execution().digest()).toList());
        cursor = page.getLast().ordinal();
      }
      assertThat(captured)
          .containsExactlyInAnyOrderElementsOf(
              originals.stream().map(OriginalNewCapacityExecution::digest).toList());
      assertThat(cursor).isEqualTo(64L);
      long initialVerificationCursor =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.verificationCursor(id));
      assertThat(initialVerificationCursor).isEqualTo(-1L);
      proof.stageVerifiedPage(id);
      boolean firstPageComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(firstPageComplete).isFalse();
      assertThatThrownBy(() -> proof.install(id)).isInstanceOf(IllegalStateException.class);
      proof.recreateTransferOwners();
      long resumedVerificationCursor =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.verificationCursor(id));
      assertThat(resumedVerificationCursor).isEqualTo(31L);
      proof.stageVerifiedPage(id);
      boolean secondPageComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(secondPageComplete).isFalse();
      proof.recreateTransferOwners();
      proof.verifyPage(id);
      boolean allPagesComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(allPagesComplete).isTrue();
      var installed = proof.install(id);
      assertThat(installed.executorFence()).isGreaterThan(proof.prior.executorFence());
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(proof.transfers.readCurrent(id, 64).controlState()).isEqualTo("COMPLETED");
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_region_owner_transfer_item WHERE"
                          + " transfer_id=? AND fence_readback IS NOT NULL AND verified_round IS"
                          + " NOT NULL",
                      id)
                  .get(0, Long.class))
          .isEqualTo(65L);
      assertThat(
              proof
                  .sql
                  .fetch(
                      "SELECT status FROM game_session_original_new_capacity_execution"
                          + " WHERE tenant_id = ?",
                      proof.execution.request().identity().tenantId())
                  .getValues("status", String.class))
          .containsOnly("INSTALL_DISPATCHED");
    }
  }

  @Test
  void finalQualificationRechecksLostFenceBeyondTheFirstPageWithoutRecreatingIt() throws Exception {
    try (var proof = new TransferSqlProof()) {
      // Decision A: settle the fixture's undispatched precharge so the freeze may proceed.
      proof.settle(proof.execution, UUID.randomUUID());
      for (int index = 0; index < 33; index++) {
        proof.seedUndeliveredDispatch(proof.newIndependentControlledOriginExecution());
      }
      UUID id = proof.begin();
      assertThat(proof.stageFencedPage(id)).hasSize(32);
      assertThat(proof.captureAndFence(id)).hasSize(1);
      proof.stageVerifiedPage(id);
      proof.recreateTransferOwners();
      proof.verifyPage(id);
      boolean allPagesComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(allPagesComplete).isTrue();
      var last =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.page(id, 31).getFirst());
      assertThat(last.ordinal()).isEqualTo(32L);
      String receipt = proof.itemImage(id);
      proof.losePhysicalExecution(last.execution());
      proof.recreateTransferOwners();
      var missingKey =
          ByteBuffer.wrap(
              ascii(
                  CanonicalGameplaySessionRedisKeys.capacityExecution(
                      last.assignment().tenantGameplayTag(),
                      last.execution().request().admissionAttemptId())));
      var missingMarkerReads = new AtomicInteger();
      var readback =
          new CommandListener() {
            @Override
            public void commandSucceeded(CommandSucceededEvent event) {
              var command = event.getCommand();
              if (command.getType() == CommandType.TYPE
                  && missingKey.equals(command.getArgs().getFirstEncodedKey())
                  && "none".equals(command.getOutput().get())) {
                missingMarkerReads.incrementAndGet();
              }
            }
          };
      proof.redis.addListener(readback);
      try {
        assertThatThrownBy(() -> proof.install(id))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW capacity execution is indeterminate");
        // Lettuce wakes the caller just before it reports the command to listeners.
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(missingMarkerReads).hasValue(1));
      } finally {
        proof.redis.removeListener(readback);
      }
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.transfers.readCurrent(id, 32).controlState()).isEqualTo("FROZEN");
      assertThat(proof.physicalExecutionExists(last.execution())).isFalse();
      assertThat(proof.itemImage(id)).isEqualTo(receipt);
      assertThat(proof.begin()).isEqualTo(id);
      assertThat(proof.captureAndFence(id)).isEmpty();
      assertThat(proof.physicalExecutionExists(last.execution())).isFalse();
    }
  }

  @Test
  void installationDoesNotReturnServingCapabilityWhenAnyCompletedMarkerIsLost() throws Exception {
    try (var proof = new TransferSqlProof();
        var administrator =
            RedisClient.create(RedisURI.create(REDIS.getHost(), REDIS.getMappedPort(6379)));
        var inspection = administrator.connect(ByteArrayCodec.INSTANCE)) {
      proof.seedUndeliveredDispatch(proof.execution);
      var secondExecution = proof.newIndependentControlledOriginExecution();
      proof.seedUndeliveredDispatch(secondExecution);
      UUID id = proof.begin();
      assertThat(proof.captureAndFence(id)).hasSize(2);
      proof.verifyPage(id);
      boolean verificationComplete =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(verificationComplete).isTrue();
      var captured =
          proof.transfers.within(transferDeadline(), ignored -> proof.transfers.page(id, -1));
      assertThat(captured).extracting(item -> item.ordinal()).containsExactly(0L, 1L);
      var survivingExecution = captured.getFirst().execution();
      var missingExecution = captured.getLast().execution();
      byte[] missingKey = proof.physicalExecutionKey(missingExecution);

      var connectionDuringInstall = new AtomicReference<String>();
      var checkedAfterCommit = new AtomicBoolean();
      var ownerAfterCommit = new AtomicReference<String>();
      var connectionAfterCommit = new AtomicReference<String>();
      var lostAfterInstall = new AtomicBoolean();
      var listener =
          new DefaultExecuteListener() {
            @Override
            public void executeEnd(ExecuteContext context) {
              String sql = context.sql();
              if (sql == null) return;
              if (sql.stripLeading()
                      .toLowerCase(Locale.ROOT)
                      .startsWith("update game_session_region_runtime_status")
                  && lostAfterInstall.compareAndSet(false, true)) {
                connectionDuringInstall.set(
                    transferReadbackClientId(inspection.sync().clientList()));
                // Keep ordinal zero so inspecting only the first marker cannot pass this proof.
                assertThat(inspection.sync().del(missingKey)).isEqualTo(1L);
              } else if (connectionDuringInstall.get() != null
                  && sql.contains("t.state='COMPLETED'")
                  && checkedAfterCommit.compareAndSet(false, true)) {
                // The independent SQL read verifies commit before inspecting the same connection.
                ownerAfterCommit.set(proof.currentOwner().ownerInstanceId());
                connectionAfterCommit.set(transferReadbackClientId(inspection.sync().clientList()));
              }
            }
          };
      DSLContext installingSql = DSL.using(proof.sql.configuration().deriveAppending(listener));
      var transfers = proof.transfers(installingSql);
      var observations =
          new CanonicalGameplayControlledRegionTransferObservationFixture(proof.clock)
              .receiver(transfers, proof.tags);
      var coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              installingSql, proof.clock, transfers, proof.capacity(installingSql), observations);

      assertThatThrownBy(() -> proof.install(coordinator, id, transferDeadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity execution is indeterminate");

      assertThat(lostAfterInstall).isTrue();
      assertThat(checkedAfterCommit).isTrue();
      assertThat(ownerAfterCommit).hasValue("sql-proof-successor");
      assertThat(connectionAfterCommit).hasValue(connectionDuringInstall.get());
      assertThat(proof.currentOwner().ownerInstanceId()).isEqualTo("sql-proof-successor");
      assertThat(proof.transfers.readCurrent(id, 0).controlState()).isEqualTo("COMPLETED");
      assertThat(proof.physicalExecutionExists(survivingExecution)).isTrue();
      assertThat(proof.physicalExecutionExists(missingExecution)).isFalse();
      assertThatThrownBy(() ->
              coordinator.recoverCompleted(
                  id, "sql-proof-successor", "e".repeat(64), transferDeadline()))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  private static String transferReadbackClientId(String clientList) {
    var clients =
        clientList.lines().filter(line -> line.contains(" user=gamesession_coord_app ")).toList();
    assertThat(clients).hasSize(1);
    return clients.getFirst().split(" ", 2)[0];
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  @SuppressWarnings("unchecked")
  void completedSuccessorIsHeldIfObservationExpiresDuringRedisClose(boolean alreadyInstalled)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      assertThat(proof.captureAndFence(id)).hasSize(1);
      proof.verifyPage(id);
      boolean verified =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(verified).isTrue();
      if (alreadyInstalled) proof.install(id);

      var wall = new AtomicLong(proof.clock.millis());
      Clock clock = mock(Clock.class);
      org.mockito.Mockito.when(clock.millis()).thenAnswer(ignored -> wall.get());
      org.mockito.Mockito.when(clock.instant())
          .thenAnswer(ignored -> Instant.ofEpochMilli(wall.get()));
      var readbackClosed = new AtomicBoolean();
      var redis = mock(RedisClient.class);
      org.mockito.Mockito.when(redis.connect(ByteArrayCodec.INSTANCE))
          .thenAnswer(ignored -> {
            var connection = proof.redis.connect(ByteArrayCodec.INSTANCE);
            return (io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>)
                java.lang.reflect.Proxy.newProxyInstance(
                    io.lettuce.core.api.StatefulRedisConnection.class.getClassLoader(),
                    new Class<?>[] {io.lettuce.core.api.StatefulRedisConnection.class},
                    (proxy, method, arguments) -> {
                      if ("closeAsync".equals(method.getName())) {
                        return connection
                            .closeAsync()
                            .thenRun(() -> {
                              if (readbackClosed.compareAndSet(false, true)) wall.addAndGet(1_100);
                            });
                      }
                      return invokeRedis(connection, method, arguments);
                    });
          });
      var transfers =
          new CanonicalGameplayRegionOwnerTransferRepository(proof.sql, clock, proof.tags);
      var receiver =
          new CanonicalGameplayControlledRegionTransferObservationFixture(
                  clock, Duration.ofSeconds(1))
              .receiver(transfers, proof.tags);
      var capacity =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              proof.sql, redis, proof.scripts, clock, proof.tags);
      var coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql, clock, transfers, capacity, receiver);
      long deadline = clock.millis() + 5_000;
      String correlation = "e".repeat(64);
      String successor = "sql-proof-successor";
      assertThatThrownBy(
              () -> {
                if (alreadyInstalled) {
                  coordinator.recoverCompleted(id, successor, correlation, deadline);
                } else {
                  proof.install(coordinator, id, deadline);
                }
              })
          .isInstanceOf(IllegalStateException.class);

      assertThat(readbackClosed).isTrue();
      assertThat(clock.millis()).isLessThan(deadline);
      assertThat(proof.currentOwner().ownerInstanceId()).isEqualTo(successor);
      assertThat(proof.transfers.readCurrent(id, 0).controlState()).isEqualTo("COMPLETED");
      assertThat(proof.coordinator.recoverCompleted(id, successor, correlation, transferDeadline()))
          .isEqualTo(proof.currentOwner());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void missingAppliedReceiptCannotQualifyCurrentTransfer(boolean installedBeforeLoss)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      assertThat(proof.captureAndFence(id)).hasSize(1);
      proof.verifyPage(id);
      boolean verified =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      assertThat(verified).isTrue();
      var expectedOwner = installedBeforeLoss ? proof.install(id) : proof.prior;
      String retainedTransfer = proof.transferImage(id);
      String retainedItem = proof.itemImage(id);
      assertThat(retainedItem).contains("\"fence_apply_issued\": true");
      assertThat(proof.physicalExecutionExists(proof.execution)).isTrue();
      var assignment = proof.tags.assignmentForTransition(proof.execution.transitionId());
      byte[] receiptKey =
          ascii(
              "session:game:capacity-transfer-receipt:{"
                  + assignment.tenantGameplayTag()
                  + "}:"
                  + proof.execution.request().admissionAttemptId());
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        assertThat(connection.sync().pexpire(receiptKey, 0)).isTrue();
        proof.recreateTransferOwners();
        if (installedBeforeLoss) {
          assertThatThrownBy(() ->
                  proof.coordinator.recoverCompleted(
                      id,
                      expectedOwner.ownerInstanceId(),
                      expectedOwner.leaseTokenCorrelation(),
                      transferDeadline()))
              .isInstanceOf(IllegalStateException.class);
        } else {
          assertThatThrownBy(() -> proof.install(id)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(connection.sync().type(receiptKey)).isEqualTo("none");
      }
      assertThat(proof.physicalExecutionExists(proof.execution)).isTrue();
      assertThat(proof.currentOwner()).isEqualTo(expectedOwner);
      assertThat(proof.transferImage(id)).isEqualTo(retainedTransfer);
      assertThat(proof.itemImage(id)).isEqualTo(retainedItem);
    }
  }

  @Test
  void terminalOnlyTransferRecoversExactCompletedSuccessorAfterOriginalFinalReceipt()
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), proof.clock);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      try (var readback =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                  proof.redis, proof.scripts, proof.clock, proof.tags)
              .finalizeOriginalNewOnce(
                  proof.admission,
                  template,
                  account,
                  issuer,
                  proof.execution,
                  transferDeadline())) {
        UUID id = proof.begin();
        assertThatThrownBy(() ->
                proof.coordinator.recoverCompleted(
                    id, "sql-proof-successor", "e".repeat(64), transferDeadline()))
            .isInstanceOf(IllegalStateException.class);

        new CanonicalGameplayBindingInventoryRepository(proof.sql)
            .commitOriginalNewFinalAdmission(readback);
        assertThat(proof.captureAndFence(id)).isEmpty();
        proof.verifyPage(id);
        boolean verified =
            proof.transfers.within(
                transferDeadline(), ignored -> proof.transfers.finishVerification(id));
        assertThat(verified).isTrue();
        var installed = proof.install(id);
        String completion = proof.transferImage(id);
        String retained = proof.originalImage();
        assertThat(proof.executionState(proof.execution)).isEqualTo("COMMITTED");
        assertThat(
                proof.coordinator.recoverCompleted(
                    id,
                    installed.ownerInstanceId(),
                    installed.leaseTokenCorrelation(),
                    transferDeadline()))
            .isEqualTo(installed);
        assertThatThrownBy(() ->
                proof.coordinator.recoverCompleted(
                    id, installed.ownerInstanceId(), "f".repeat(64), transferDeadline()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(proof.currentOwner()).isEqualTo(installed);
        assertThat(proof.transferImage(id)).isEqualTo(completion);
        assertThat(proof.originalImage()).isEqualTo(retained);
      }
    }
  }

  @Test
  void installationResumesFrozenTransferWhenTheOriginalAbortedBeforeCapture() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      assertThat(id).isNotNull();
      assertThat(proof.itemImage(id)).isEqualTo("[]");
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();
      String tag =
          proof.tags.assignmentForTransition(proof.execution.transitionId()).tenantGameplayTag();
      assertThat(proof.fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
      String originalExecution = proof.originalImage();
      var original = proof.region.installation();
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        connection.sync().pexpire(ascii(original.grant.key()), 0);
        assertThat(connection.sync().get(ascii(original.grant.key()))).isNull();
      }
      proof.recreateTransferOwners();

      var installed =
          CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
              proof.sql,
              proof.redis,
              proof.coordinationUri,
              RedisScriptCatalog.fromContributions(
                  List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution())),
              original,
              proof.upstream.resolver,
              proof.coordinator,
              proof.clock.millis() + Duration.ofSeconds(15).toMillis());

      assertThat(installed.status.executorFence()).isGreaterThan(proof.prior.executorFence());
      assertThat(installed.status).isEqualTo(proof.currentOwner());
      assertThat(installed.evidence).isNull();
      assertThat(proof.transfers.readCurrent(id, 0).controlState()).isEqualTo("COMPLETED");
      assertThat(proof.itemImage(id)).contains(proof.execution.digest());
      assertThat(proof.physicalExecutionExists(proof.execution, tag)).isTrue();
      assertThat(proof.originalImage()).isEqualTo(originalExecution);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false, false, false, false, false, false",
    "true, false, false, false, false, false",
    "false, true, false, false, false, false",
    "true, true, false, false, false, false",
    "true, false, true, false, false, false",
    "true, false, false, true, false, false",
    "false, false, false, false, true, false",
    "false, false, false, false, false, true"
  })
  void expiredProtectedObservationCannotIssueTransferMutation(
      boolean prepareBeforeExpiry,
      boolean unchangedWallClock,
      boolean expireAfterApplyUpdate,
      boolean expireAfterSealUpdate,
      boolean expireAfterDispatchUpdate,
      boolean expireAfterDispatchObservationDeadline)
      throws Exception {
    var wall = new AtomicLong();
    var expires = new AtomicLong();
    var issued = new AtomicBoolean();
    var sealWritten = new AtomicBoolean();
    var dispatchWritten = new AtomicBoolean();
    var dispatchObservationDeadline = new AtomicReference<io.grpc.Deadline>();
    var listener =
        new DefaultExecuteListener() {
          @Override
          public void executeEnd(ExecuteContext context) {
            String statement = context.sql();
            if ((expireAfterDispatchUpdate || expireAfterDispatchObservationDeadline)
                && statement != null
                && statement.contains("SET fence_dispatch_id=")
                && context.rows() == 1) {
              dispatchWritten.set(true);
              if (expireAfterDispatchUpdate) wall.set(expires.get());
              if (expireAfterDispatchObservationDeadline) {
                org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> dispatchObservationDeadline.get().isExpired());
              }
            }
            if (expireAfterApplyUpdate
                && statement != null
                && statement.contains("SET fence_apply_issued=true")
                && context.rows() == 1) {
              issued.set(true);
              wall.set(expires.get());
            }
            if (expireAfterSealUpdate
                && statement != null
                && statement.contains("SET fence_prepare_seal=")
                && context.rows() == 1) {
              sealWritten.set(true);
              wall.set(expires.get());
            }
          }
        };
    try (var proof = new TransferSqlProof(listener)) {
      proof.seedUndeliveredDispatch(proof.execution);
      wall.set(proof.clock.millis());
      Clock clock = org.mockito.Mockito.mock(Clock.class);
      org.mockito.Mockito.when(clock.millis()).thenAnswer(ignored -> wall.get());
      org.mockito.Mockito.when(clock.instant())
          .thenAnswer(ignored -> Instant.ofEpochMilli(wall.get()));
      var transfers =
          new CanonicalGameplayRegionOwnerTransferRepository(proof.sql, clock, proof.tags);
      var observations =
          new CanonicalGameplayControlledRegionTransferObservationFixture(
                  clock, Duration.ofSeconds(3))
              .receiver(transfers, proof.tags);
      UUID id = proof.begin();
      long deadline = proof.clock.millis() + 10_000;
      transfers.within(
          deadline,
          budget -> {
            var item = transfers.capture(id).getFirst();
            var before = observations.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            expires.set(before.expiresAtEpochMillis());
            dispatchObservationDeadline.set(before.observationDeadline());
            if (expireAfterDispatchUpdate || expireAfterDispatchObservationDeadline) {
              String retainedItem = proof.itemImage(id);
              assertThatThrownBy(() -> transfers.fenceDispatch(item, before))
                  .isInstanceOf(org.jooq.exception.DataAccessException.class);
              assertThat(dispatchWritten).isTrue();
              if (expireAfterDispatchUpdate) {
                assertThat(wall.get()).isGreaterThanOrEqualTo(expires.get());
              } else {
                assertThat(wall.get()).isLessThan(expires.get());
                assertThat(before.observationDeadline().isExpired()).isTrue();
              }
              assertThat(proof.itemImage(id)).isEqualTo(retainedItem);
              assertThat(
                      proof
                          .sql
                          .fetchSingle(
                              "SELECT incarnation_digest FROM game_session_region_owner_transfer"
                                  + " WHERE transfer_id=?",
                              id)
                          .get("incarnation_digest", String.class))
                  .isNull();
              return null;
            }
            var dispatch = transfers.fenceDispatch(item, before);
            if (prepareBeforeExpiry) {
              var owner =
                  new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      proof.redis,
                      proof.scripts,
                      clock,
                      proof.tags.withCapacityExecutionDsl(budget.sql(proof.sql)),
                      () ->
                          CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                              proof.redis, budget),
                      budget::remainingMillis,
                      budget::awaitAsyncClose);
              var prepared =
                  owner.prepareTransferReceipt(
                      item.execution(), item.candidate(), item.assignment(), dispatch, deadline);
              if (expireAfterSealUpdate) {
                String beforeSeal = proof.itemImage(id);
                assertThatThrownBy(() -> dispatch.seal(prepared))
                    .isInstanceOf(org.jooq.exception.DataAccessException.class);
                assertThat(sealWritten).isTrue();
                assertThat(dispatch.sealed()).isFalse();
                assertThat(proof.itemImage(id)).isEqualTo(beforeSeal);
                return null;
              }
              dispatch.seal(prepared);
            }
            String retainedItem = proof.itemImage(id);
            if (unchangedWallClock) {
              org.awaitility.Awaitility.await()
                  .atMost(Duration.ofSeconds(4))
                  .until(before.observationDeadline()::isExpired);
              assertThat(wall.get()).isLessThan(before.expiresAtEpochMillis());
            } else if (!expireAfterApplyUpdate) {
              wall.set(before.expiresAtEpochMillis());
            }
            assertThat(wall.get()).isLessThan(deadline);
            if (prepareBeforeExpiry) {
              var refusal =
                  assertThatThrownBy(
                      () -> dispatch.claimApply(System.nanoTime() + TimeUnit.MINUTES.toNanos(1)));
              if (expireAfterApplyUpdate) {
                refusal
                    .isInstanceOf(org.jooq.exception.DataAccessException.class)
                    .hasStackTraceContaining("requireBeforeFenceClaimCutoff");
              } else {
                refusal.isInstanceOf(IllegalStateException.class);
              }
            } else {
              assertThatThrownBy(() ->
                      dispatch.issuePreparation(System.nanoTime() + TimeUnit.MINUTES.toNanos(1)))
                  .isInstanceOf(IllegalStateException.class);
            }
            assertThat(issued.get()).isEqualTo(expireAfterApplyUpdate);
            assertThat(wall.get()).isLessThan(budget.absoluteDeadlineMillis());
            assertThat(proof.itemImage(id)).isEqualTo(retainedItem);
            return null;
          });
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void transferReceiptWireDeadlineCannotExceedEitherCutoff(boolean operationEndsFirst)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      var observations =
          new CanonicalGameplayControlledRegionTransferObservationFixture(
                  proof.clock, Duration.ofSeconds(operationEndsFirst ? 6 : 3))
              .receiver(proof.transfers, proof.tags);
      UUID id = proof.begin();
      long startedAt = proof.clock.millis();
      long operationExpiry = startedAt + OperationDeadline.MAX_MILLIS;
      long requestedMutationExpiry = operationEndsFirst ? startedAt + 3_500L : operationExpiry;
      var wireDeadlines = new java.util.LinkedHashMap<ReceiptAction, Long>();
      var redisTimeSample = new AtomicReference<List<byte[]>>();
      var redisTimeReads = new AtomicInteger();
      var sampledConnection = new AtomicReference<StatefulRedisConnection<byte[], byte[]>>();
      var preparedReadConnection = new AtomicReference<StatefulRedisConnection<byte[], byte[]>>();
      var applyConnection = new AtomicReference<StatefulRedisConnection<byte[], byte[]>>();
      var remainingAtRedisTime = new AtomicLong();
      proof.transfers.within(
          OperationDeadline.start(proof.clock, operationExpiry),
          budget -> {
            var item = proof.transfers.capture(id).getFirst();
            var before = observations.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            var mutation = budget.deadline().withWallLimit(proof.clock, requestedMutationExpiry);
            var observation = dispatch.observationDeadline();
            assertThat(mutation.toGrpcDeadline().isBefore(observation.toGrpcDeadline()))
                .as("which exact cutoff limits the submitted APPLY")
                .isEqualTo(operationEndsFirst);
            if (!operationEndsFirst) {
              assertThat(observation.toGrpcDeadline().isBefore(mutation.toGrpcDeadline())).isTrue();
            }
            var constrained =
                mutation
                    .withLimit(observation)
                    .withWallLimit(proof.clock, dispatch.observationExpiry());
            var owner =
                new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    proof.redis,
                    proof.scripts,
                    proof.clock,
                    proof.tags.withCapacityExecutionDsl(budget.sql(proof.sql)),
                    () -> {
                      var connection =
                          CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                              proof.redis, budget);
                      return recordingReceiptDeadline(
                          connection,
                          wireDeadlines,
                          redisTimeSample,
                          redisTimeReads,
                          () -> {
                            sampledConnection.set(connection);
                            remainingAtRedisTime.set(
                                constrained
                                    .toGrpcDeadline(proof.clock)
                                    .timeRemaining(TimeUnit.MILLISECONDS));
                          },
                          action -> {
                            if (action == ReceiptAction.READ_PREPARED) {
                              preparedReadConnection.set(connection);
                            } else if (action == ReceiptAction.APPLY) {
                              applyConnection.set(connection);
                            }
                          });
                    },
                    budget::remainingMillis,
                    budget::awaitAsyncClose);
            dispatch.seal(
                owner.prepareTransferReceipt(
                    item.execution(), item.candidate(), item.assignment(), dispatch, mutation));
            assertThat(
                    owner.applyTransferReceipt(
                        item.execution(), item.candidate(), item.assignment(), dispatch, mutation))
                .isEqualTo(
                    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                        .CAPACITY_EXECUTION_FENCED_INDETERMINATE);
            assertThat(wireDeadlines.keySet())
                .containsExactly(
                    ReceiptAction.PREPARE, ReceiptAction.READ_PREPARED, ReceiptAction.APPLY);
            assertThat(wireDeadlines.get(ReceiptAction.PREPARE)).isEqualTo(1L);
            assertThat(wireDeadlines.get(ReceiptAction.READ_PREPARED)).isEqualTo(1L);
            assertThat(redisTimeReads).hasValue(1);
            // The fixture authenticates as gamesession_coord_app and disables reconnection.
            assertThat(sampledConnection.get()).isNotNull();
            assertThat(preparedReadConnection.get()).isSameAs(sampledConnection.get());
            assertThat(applyConnection.get()).isSameAs(sampledConnection.get());
            var sampledTime = redisTimeSample.get();
            assertThat(sampledTime).isNotNull().hasSize(2);
            long redisSampleMillis =
                Long.parseLong(new String(sampledTime.getFirst(), StandardCharsets.US_ASCII))
                        * 1_000L
                    + Long.parseLong(new String(sampledTime.get(1), StandardCharsets.US_ASCII))
                        / 1_000L;
            long projectedRemainingMillis =
                wireDeadlines.get(ReceiptAction.APPLY) - redisSampleMillis;
            long remainingAtReplyMillis = remainingAtRedisTime.get();
            assertThat(remainingAtReplyMillis).isPositive();
            assertThat(projectedRemainingMillis)
                .as("the APPLY projection cannot extend the budget remaining after Redis TIME")
                .isPositive()
                .isLessThanOrEqualTo(remainingAtReplyMillis);
            return null;
          });
      assertThat(proof.physicalExecutionExists(proof.execution)).isTrue();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void transferReceiptRefusesApplyAtAnElapsedRedisCutoffWithoutWriting() throws Exception {
    try (var proof = new TransferSqlProof();
        var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      var redis = connection.sync();
      assertThat(redis.aclWhoami()).isEqualTo("gamesession_coord_app");
      var descriptor = proof.scripts.require("game-session.region-transfer-receipt.v1");
      String sha;
      try (var script =
          getClass().getClassLoader().getResourceAsStream(descriptor.resourcePath())) {
        assertThat(script).isNotNull();
        sha = redis.scriptLoad(script.readAllBytes());
      }

      var execution = item.execution();
      var tag = item.assignment().tenantGameplayTag();
      var attempt = execution.request().admissionAttemptId();
      byte[][] keys = {
        ascii(CanonicalGameplaySessionRedisKeys.capacityExecution(tag, attempt)),
        ascii(CanonicalGameplaySessionRedisKeys.capacityTransferReceipt(tag, attempt))
      };
      byte[] nonce = ascii(UUID.randomUUID().toString());
      var time = redis.time();
      long elapsedCutoff =
          Long.parseLong(new String(time.getFirst(), StandardCharsets.US_ASCII)) * 1_000L
              + Long.parseLong(new String(time.get(1), StandardCharsets.US_ASCII)) / 1_000L
              - 1_000L;
      byte[][] args = {
        ascii("PREPARE"),
        execution.canonicalBytes(),
        ascii(execution.digest()),
        ascii(UUID.randomUUID().toString()),
        ascii("sha256:" + "a".repeat(64)),
        nonce,
        ascii("1"),
        ascii(tag),
        ascii(item.assignment().tenantId().toString())
      };
      List<Object> prepared = redis.evalsha(sha, ScriptOutputType.MULTI, keys, args);
      assertThat(prepared).hasSize(3);
      assertThat(prepared.getFirst()).isEqualTo(1L);
      assertThat((byte[]) prepared.get(1)).isEqualTo(nonce);
      assertThat((byte[]) prepared.get(2)).isEqualTo(ascii("PREPARED"));
      assertThat(redis.exists(keys[0])).isZero();
      assertThat(redis.hget(keys[1], ascii("schema")))
          .isEqualTo(ascii("gs-region-transfer-receipt/v1"));
      var fields = List.of("digest", "dispatch", "incarnation", "nonce", "schema", "state");
      var before = fields.stream().map(field -> redis.hget(keys[1], ascii(field))).toList();

      args[0] = ascii("APPLY");
      args[6] = ascii(Long.toString(elapsedCutoff));
      List<Object> refused = redis.evalsha(sha, ScriptOutputType.MULTI, keys, args);
      assertThat(refused).hasSize(3);
      assertThat(refused.getFirst()).isEqualTo(-1L);
      assertThat((byte[]) refused.get(1)).isEqualTo(nonce);
      assertThat((byte[]) refused.get(2)).isEqualTo(ascii("PREPARED"));
      assertThat(redis.exists(keys[0])).isZero();
      assertThat(redis.hlen(keys[1])).isEqualTo((long) fields.size());
      for (int i = 0; i < fields.size(); i++) {
        assertThat(redis.hget(keys[1], ascii(fields.get(i)))).isEqualTo(before.get(i));
      }
    }
  }

  private static io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>
      recordingReceiptDeadline(
          io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]> real,
          java.util.Map<ReceiptAction, Long> deadlines,
          AtomicReference<List<byte[]>> redisTimeSample,
          AtomicInteger redisTimeReads,
          Runnable afterTimeReply,
          java.util.function.Consumer<ReceiptAction> onAction) {
    return recordingTransferSubmission(
        real,
        (action, cutoff) -> {
          if (deadlines.putIfAbsent(action, cutoff) != null) {
            throw new AssertionError("Transfer receipt action was submitted more than once");
          }
          onAction.accept(action);
        },
        () -> {},
        redisTimeSample,
        redisTimeReads,
        afterTimeReply);
  }

  private static RedisClient recordingTransferRedis(
      RedisClient real,
      java.util.function.BiConsumer<ReceiptAction, Long> onSubmission,
      Runnable onLegacyFence) {
    var observed = mock(RedisClient.class);
    org.mockito.Mockito.when(observed.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(ignored ->
            recordingTransferSubmission(
                real.connect(ByteArrayCodec.INSTANCE),
                onSubmission,
                onLegacyFence,
                null,
                null,
                null));
    return observed;
  }

  @SuppressWarnings("unchecked")
  private static io.lettuce.core.RedisFuture<?> recordRedisTime(
      io.lettuce.core.RedisFuture<?> actual,
      AtomicReference<List<byte[]>> redisTimeSample,
      Runnable afterTimeReply) {
    return (io.lettuce.core.RedisFuture<?>)
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.RedisFuture.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.RedisFuture.class},
            (proxy, method, arguments) -> {
              Object result;
              try {
                result = method.invoke(actual, arguments);
              } catch (java.lang.reflect.InvocationTargetException failure) {
                throw failure.getCause();
              }
              if ("get".equals(method.getName())
                  && result instanceof List<?> values
                  && values.size() == 2
                  && values.get(0) instanceof byte[] seconds
                  && values.get(1) instanceof byte[] micros) {
                redisTimeSample.set(List.of(seconds.clone(), micros.clone()));
                // Spend time after Redis sampled TIME and before the owner receives the reply.
                Thread.sleep(Duration.ofMillis(150));
                afterTimeReply.run();
              }
              return result;
            });
  }

  @SuppressWarnings("unchecked")
  private static io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>
      recordingTransferSubmission(
          io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]> real,
          java.util.function.BiConsumer<ReceiptAction, Long> onSubmission,
          Runnable onLegacyFence,
          AtomicReference<List<byte[]>> redisTimeSample,
          AtomicInteger redisTimeReads,
          Runnable afterTimeReply) {
    var actual = real.async();
    Object observed =
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.api.async.RedisAsyncCommands.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.api.async.RedisAsyncCommands.class},
            (proxy, method, arguments) -> {
              if (redisTimeSample != null && "time".equals(method.getName())) {
                redisTimeReads.incrementAndGet();
                return recordRedisTime(
                    (io.lettuce.core.RedisFuture<?>) invokeRedis(actual, method, arguments),
                    redisTimeSample,
                    afterTimeReply);
              }
              var values = transferSubmissionArguments(method, arguments);
              if (values != null) {
                if (values.length == 9) {
                  // Inspect only the operation type and numeric deadline.
                  var action =
                      ReceiptAction.valueOf(new String(values[0], StandardCharsets.US_ASCII));
                  long expires = Long.parseLong(new String(values[6], StandardCharsets.US_ASCII));
                  onSubmission.accept(action, expires);
                } else if (isLegacyFence(values)) {
                  onLegacyFence.run();
                }
              }
              return invokeRedis(actual, method, arguments);
            });
    return (io.lettuce.core.api.StatefulRedisConnection<byte[], byte[]>)
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.api.StatefulRedisConnection.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.api.StatefulRedisConnection.class},
            (proxy, method, arguments) ->
                "async".equals(method.getName()) ? observed : invokeRedis(real, method, arguments));
  }

  private static byte[][] transferSubmissionArguments(
      java.lang.reflect.Method method, Object[] arguments) {
    if ("evalsha".equals(method.getName())
        && arguments.length == 4
        && arguments[3] instanceof byte[][] values) {
      return values;
    }
    return null;
  }

  private static boolean isLegacyFence(byte[][] values) {
    return values.length == 21 && java.util.Arrays.equals(values[17], ascii("FENCE"));
  }

  @Test
  void installationRefusesSignedEvidenceThatExpiresWhileAcquiringTheRegionLock() throws Exception {
    try (var proof = new TransferSqlProof()) {
      // Decision A: settle the fixture's undispatched precharge so the freeze may proceed.
      proof.settle(proof.execution, UUID.randomUUID());
      proof.seedUndeliveredDispatch(proof.newIndependentControlledOriginExecution());
      var wall = new AtomicLong(proof.clock.millis());
      Clock clock = org.mockito.Mockito.mock(Clock.class);
      org.mockito.Mockito.when(clock.millis()).thenAnswer(ignored -> wall.get());
      org.mockito.Mockito.when(clock.instant())
          .thenAnswer(ignored -> Instant.ofEpochMilli(wall.get()));
      var expireAfterLock = new AtomicBoolean();
      var listener =
          new DefaultExecuteListener() {
            @Override
            public void executeEnd(ExecuteContext context) {
              String sql = context.sql();
              if (sql != null
                  && sql.contains("pg_advisory_xact_lock")
                  && expireAfterLock.compareAndSet(true, false)) wall.addAndGet(1_100);
            }
          };
      DSLContext installingSql = DSL.using(proof.sql.configuration().deriveAppending(listener));
      var transfers =
          new CanonicalGameplayRegionOwnerTransferRepository(installingSql, clock, proof.tags);
      var observations =
          new CanonicalGameplayControlledRegionTransferObservationFixture(
                  clock, Duration.ofSeconds(1))
              .receiver(transfers, proof.tags);
      var coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              installingSql, clock, transfers, proof.capacity(installingSql), observations);
      UUID id =
          coordinator.advanceWithSuccessorGrant(
              proof.scope, proof.prior, wall.get() + 5_000, null, budget -> budget.check());
      assertThat(id).isNotNull();
      String retained = proof.itemImage(id);
      String retainedParent = transferWithoutSuccessorReservation(proof.sql, id);
      expireAfterLock.set(true);
      long deadline = wall.get() + 5_000;
      assertThatThrownBy(() -> proof.install(coordinator, id, deadline))
          .isInstanceOf(IllegalStateException.class);
      assertThat(expireAfterLock).isFalse();
      assertThat(wall.get()).isLessThan(deadline);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.transfers.readCurrent(id, 0).controlState()).isEqualTo("FROZEN");
      assertThat(transferWithoutSuccessorReservation(proof.sql, id)).isEqualTo(retainedParent);
      var reservation =
          proof.sql.fetchSingle(
              "SELECT successor_owner_id,successor_owner_fence,successor_lease_correlation"
                  + " FROM game_session_region_owner_transfer WHERE transfer_id=?",
              id);
      Long reservedFence = reservation.get("successor_owner_fence", Long.class);
      if (reservedFence == null) {
        assertThat(reservation.get("successor_owner_id", String.class)).isNull();
        assertThat(reservation.get("successor_lease_correlation", String.class)).isNull();
      } else {
        // The existing TransferSqlProof.install uses this controlled successor tuple.
        assertThat(reservation.get("successor_owner_id", String.class))
            .isEqualTo("sql-proof-successor");
        assertThat(reservation.get("successor_lease_correlation", String.class))
            .isEqualTo("e".repeat(64));
        assertThat(reservedFence).isGreaterThan(proof.prior.executorFence().longValueExact());
      }
      assertThat(proof.itemImage(id)).isEqualTo(retained);
    }
  }

  private static String transferWithoutSuccessorReservation(DSLContext sql, UUID transferId) {
    return sql.fetchSingle(
            "SELECT (to_jsonb(t) - 'successor_owner_id' - 'successor_owner_fence'"
                + " - 'successor_lease_correlation')::text"
                + " FROM game_session_region_owner_transfer t WHERE transfer_id=?",
            transferId)
        .get(0, String.class);
  }

  @Test
  void capturedOriginalThatBecomesTerminalStillRequiresQualifiedTransferCompletion()
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), proof.clock);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      try (var readback =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                  proof.redis, proof.scripts, proof.clock, proof.tags)
              .finalizeOriginalNewOnce(
                  proof.admission,
                  template,
                  account,
                  issuer,
                  proof.execution,
                  transferDeadline())) {
        UUID id = proof.begin();
        var captured =
            proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id));
        assertThat(captured)
            .extracting(item -> item.execution().digest())
            .containsExactly(proof.execution.digest());
        new CanonicalGameplayBindingInventoryRepository(proof.sql)
            .commitOriginalNewFinalAdmission(readback);
        assertThat(proof.executionState(proof.execution)).isEqualTo("COMMITTED");
        var frozenOriginal =
            proof.transfers.within(
                transferDeadline(),
                ignored -> proof.transfers.frozenOriginal(proof.execution.transitionId()));
        assertThat(frozenOriginal.transferId()).isEqualTo(id);
        assertThat(frozenOriginal.executionDigest()).isEqualTo(proof.execution.digest());
        String frozen = proof.transferImage(id);
        String inventory = proof.itemImage(id);
        assertThatThrownBy(
                () -> proof.rawCompleteAndInstall(id, "sql-proof-successor", "e".repeat(64), true))
            .rootCause()
            .isInstanceOfSatisfying(
                org.postgresql.util.PSQLException.class,
                failure -> {
                  assertThat(failure.getSQLState()).isEqualTo("23514");
                  assertThat(failure.getMessage())
                      .contains(
                          "Captured region transfer item lacks its full exact current receipt");
                });
        assertThat(proof.currentOwner()).isEqualTo(proof.prior);
        assertThat(proof.transferImage(id)).isEqualTo(frozen);
        assertThat(proof.itemImage(id)).isEqualTo(inventory);
        var status = new CanonicalGameplayRegionRuntimeStatusRepository(proof.sql);

        assertThatThrownBy(() ->
                status.installOwner(
                    proof.scope,
                    proof.prior.regionEpoch(),
                    proof.prior,
                    "e".repeat(64),
                    "game-session-service",
                    "sql-proof-successor",
                    proof.clock.instant(),
                    null,
                    status.findTimelinePreparation(proof.scope).orElseThrow(),
                    null))
            .isInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage("Normal region owner transfer is held");
        assertThat(proof.currentOwner()).isEqualTo(proof.prior);
        assertThat(proof.transferImage(id)).isEqualTo(frozen);
        assertThat(proof.itemImage(id)).isEqualTo(inventory);

        proof.fence(captured.getFirst());
        proof.verifyPage(id);
        boolean verified =
            proof.transfers.within(
                transferDeadline(), ignored -> proof.transfers.finishVerification(id));
        assertThat(verified).isTrue();
        var installed = proof.install(id);
        assertThat(installed.ownerInstanceId()).isEqualTo("sql-proof-successor");
        assertThat(proof.executionState(proof.execution)).isEqualTo("COMMITTED");
        var item = captured.getFirst();
        assertThat(proof.transfers.readCurrent(id, item.ordinal()).controlState())
            .isEqualTo("COMPLETED");
        String completed = proof.transferImage(id);
        String receipt = proof.itemImage(id);
        String original = proof.originalImage();
        // The player logs out: the retained marker, then the replaced session and indexes.
        UUID logoutId = UUID.randomUUID();
        byte[] serving;
        var binding = proof.admission.candidate().bindingIdentity().bindingRef();
        try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
          serving =
              connection
                  .sync()
                  .get(
                      CanonicalGameplaySessionRedisKeys.session(item.assignment(), binding)
                          .getBytes(StandardCharsets.UTF_8));
        }
        new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(proof.sql)
            .prepare(
                logoutId,
                proof.admission.candidate(),
                OriginalNewCapacityExecution.sha256(serving),
                proof.execution,
                serving);
        proof
            .capacity(proof.sql)
            .installAdmittedLogoutFence(logoutId, proof.execution, transferDeadline());
        for (String lifecycle : List.of("TERMINAL_UNRESOLVED", "TERMINAL")) {
          // Model only the inventory state that the rest of the teardown leaves.
          proof.sql.transaction(configuration -> {
            var tx = org.jooq.impl.DSL.using(configuration);
            tx.execute("SET LOCAL session_replication_role = 'replica'");
            assertThat(
                    tx.execute(
                        "UPDATE game_session_canonical_gameplay_binding_inventory"
                            + " SET lifecycle=? WHERE transition_id=?",
                        lifecycle,
                        proof.execution.transitionId()))
                .isEqualTo(1);
          });
          assertThatThrownBy(
                  () -> proof.tags.assignmentForTransition(proof.execution.transitionId()))
              .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
          assertThat(
                  proof.coordinator.recoverCompleted(
                      id,
                      installed.ownerInstanceId(),
                      installed.leaseTokenCorrelation(),
                      transferDeadline()))
              .isEqualTo(installed);
        }
        assertThatThrownBy(() ->
                proof.coordinator.recoverCompleted(
                    id, installed.ownerInstanceId(), "f".repeat(64), transferDeadline()))
            .isInstanceOf(IllegalStateException.class);
        String tag = item.assignment().tenantGameplayTag();
        try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
          assertThat(connection.sync().del(proof.physicalExecutionKey(proof.execution, tag)))
              .isEqualTo(1L);
        }
        assertThatThrownBy(() ->
                proof.coordinator.recoverCompleted(
                    id,
                    installed.ownerInstanceId(),
                    installed.leaseTokenCorrelation(),
                    transferDeadline()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(proof.physicalExecutionExists(proof.execution, tag)).isFalse();
        assertThat(proof.currentOwner()).isEqualTo(installed);
        assertThat(proof.transferImage(id)).isEqualTo(completed);
        assertThat(proof.itemImage(id)).isEqualTo(receipt);
        assertThat(proof.originalImage()).isEqualTo(original);
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "admissionAt,+1",
    "continuityExpiresAt,-1",
    "sessionSha1,0000000000000000000000000000000000000000"
  })
  void committedTransferRejectsPhysicalMetadataDrift(String field, String replacement)
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), proof.clock);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      try (var readback =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                  proof.redis, proof.scripts, proof.clock, proof.tags)
              .finalizeOriginalNewOnce(
                  proof.admission,
                  template,
                  account,
                  issuer,
                  proof.execution,
                  transferDeadline())) {
        UUID id = proof.begin();
        var item =
            proof.transfers.within(
                transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
        new CanonicalGameplayBindingInventoryRepository(proof.sql)
            .commitOriginalNewFinalAdmission(readback);
        proof.fence(item);
        String retained = proof.itemImage(id);
        String original = proof.originalImage();
        String tag =
            proof.tags.assignmentForTransition(proof.execution.transitionId()).tenantGameplayTag();
        byte[] key =
            ("session:game:capacity-execution:{"
                    + tag
                    + "}:"
                    + proof.execution.request().admissionAttemptId())
                .getBytes(StandardCharsets.UTF_8);
        try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
          byte[] name = field.getBytes(StandardCharsets.UTF_8);
          byte[] prior = connection.sync().hget(key, name);
          assertThat(prior).isNotNull();
          String changedValue = replacement;
          if (field.equals("admissionAt") || field.equals("continuityExpiresAt")) {
            byte[] admissionAtBytes =
                connection.sync().hget(key, "admissionAt".getBytes(StandardCharsets.UTF_8));
            byte[] continuityExpiresAtBytes =
                connection.sync().hget(key, "continuityExpiresAt".getBytes(StandardCharsets.UTF_8));
            assertThat(admissionAtBytes).isNotNull();
            assertThat(continuityExpiresAtBytes).isNotNull();
            long admissionAt = Long.parseLong(new String(admissionAtBytes, StandardCharsets.UTF_8));
            long continuityExpiresAt =
                Long.parseLong(new String(continuityExpiresAtBytes, StandardCharsets.UTF_8));
            assertThat(continuityExpiresAt - admissionAt)
                .as("original continuity window remains within receipt shape bounds")
                .isBetween(1L, 300_000L);
            changedValue =
                Long.toString(
                    field.equals("admissionAt")
                        ? admissionAt + Long.parseLong(replacement)
                        : continuityExpiresAt + Long.parseLong(replacement));
            long changedAdmissionAt =
                field.equals("admissionAt") ? Long.parseLong(changedValue) : admissionAt;
            long changedContinuityExpiresAt =
                field.equals("continuityExpiresAt")
                    ? Long.parseLong(changedValue)
                    : continuityExpiresAt;
            assertThat(changedContinuityExpiresAt - changedAdmissionAt)
                .as("changed timestamp still passes receipt shape validation")
                .isBetween(1L, 300_000L);
          }
          connection.sync().hset(key, name, changedValue.getBytes(StandardCharsets.UTF_8));
          assertThatThrownBy(
                  () -> proof.capacity(proof.sql).readTransferFence(item, transferDeadline()))
              .isInstanceOf(IllegalStateException.class);
          assertThat(proof.itemImage(id)).isEqualTo(retained);
          assertThat(proof.originalImage()).isEqualTo(original);
          assertThat(proof.currentOwner()).isEqualTo(proof.prior);
          connection.sync().hset(key, name, prior);
          assertThat(proof.capacity(proof.sql).readTransferFence(item, transferDeadline()))
              .isNotNull();
        }
      }
    }
  }

  @Test
  void standaloneTransferObservationCancelsBlockedSqlAtItsExplicitDeadline() throws Exception {
    String observationQuery = "game_session_region_owner_transfer t JOIN";
    var observationEntered = new CountDownLatch(1);
    var observeStatement = new AtomicBoolean();
    var listener =
        new DefaultExecuteListener() {
          @Override
          public void executeStart(ExecuteContext context) {
            String statement = context.sql();
            if (statement != null
                && statement.contains(observationQuery)
                && observeStatement.compareAndSet(true, false)) observationEntered.countDown();
          }
        };
    try (var proof = new TransferSqlProof(listener);
        var lock =
            java.sql.DriverManager.getConnection(
                boundedControlUrl(proof),
                proof.fixture.databaseSettings().username(),
                proof.fixture.databaseSettings().password());
        var observer =
            java.sql.DriverManager.getConnection(
                boundedControlUrl(proof),
                proof.fixture.databaseSettings().username(),
                proof.fixture.databaseSettings().password())) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var captured =
          proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id));
      assertThat(captured).hasSize(1);
      long ordinal = captured.getFirst().ordinal();
      var cutoffAtRead = new AtomicLong();
      var receiver = org.mockito.Mockito.spy(proof.receiver);
      org.mockito.Mockito.doAnswer(
              invocation -> {
                CanonicalGameplayOriginalNewCapacityExecutionBudget budget =
                    invocation.getArgument(2);
                cutoffAtRead.set(budget.absoluteDeadlineMillis());
                return invocation.callRealMethod();
              })
          .when(receiver)
          .observeForRegionOwnerTransfer(
              org.mockito.ArgumentMatchers.eq(id),
              org.mockito.ArgumentMatchers.eq(ordinal),
              org.mockito.ArgumentMatchers.any(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class));
      lock.setSchema(proof.sql.fetchSingle("SELECT current_schema()").get(0, String.class));
      lock.setAutoCommit(false);
      int blockerPid;
      try (var statement = lock.createStatement()) {
        statement.execute("LOCK TABLE game_session_region_owner_transfer IN ACCESS EXCLUSIVE MODE");
        try (var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
          assertThat(rows.next()).isTrue();
          blockerPid = rows.getInt(1);
        }
      }
      var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
      try (AutoCloseable shutdown =
          () -> {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
                .as("bounded SQL observation caller termination")
                .isTrue();
          }) {
        var elapsedNanos = new AtomicLong();
        var completedAtNanos = new AtomicLong();
        observeStatement.set(true);
        long cutoffNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        long absoluteCutoff = proof.clock.millis() + 3_000L;
        var pending =
            worker.submit(() -> {
              long started = System.nanoTime();
              try {
                receiver.observeForRegionOwnerTransfer(id, ordinal, absoluteCutoff);
              } finally {
                elapsedNanos.set(System.nanoTime() - started);
                completedAtNanos.set(System.nanoTime());
              }
            });
        try (AutoCloseable cancel = () -> pending.cancel(true);
            AutoCloseable rollback = lock::rollback) {
          awaitGate(observationEntered, pending, "Protected observation did not reach its read");
          assertThat(cutoffAtRead.get())
              .as("the projected cutoff can round down but must not extend the original window")
              .isBetween(absoluteCutoff - 250L, absoluteCutoff);
          var observerSql = DSL.using(observer, proof.sql.dialect());
          String observationQueryPattern = "%" + observationQuery + "%";
          int waitingPid =
              org.awaitility.Awaitility.await()
                  .atMost(Duration.ofSeconds(2))
                  .pollInterval(Duration.ofMillis(10))
                  .until(
                      () ->
                          observerSql
                              .fetchSingle(
                                  "SELECT min(pid) FROM pg_stat_activity"
                                      + " WHERE datname = current_database()"
                                      + " AND wait_event_type = 'Lock'"
                                      + " AND ? = ANY(pg_blocking_pids(pid)) AND query LIKE ?",
                                  blockerPid,
                                  observationQueryPattern)
                              .get(0, Integer.class),
                      java.util.Objects::nonNull);
          // Sample the exact backend independently of the caller's return and test scheduling.
          var retirement =
              worker.submit(() ->
                  org.awaitility.Awaitility.await()
                      .pollDelay(Duration.ZERO)
                      .atMost(Duration.ofSeconds(5))
                      .pollInterval(Duration.ofMillis(10))
                      .until(() ->
                          !observerSql
                              .fetchSingle(
                                  "SELECT EXISTS (SELECT 1 FROM pg_stat_activity"
                                      + " WHERE pid = ? AND state = 'active' AND query LIKE ?)",
                                  waitingPid,
                                  observationQueryPattern)
                              .get(0, Boolean.class)));
          assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
              .isInstanceOf(java.util.concurrent.ExecutionException.class)
              .hasCauseInstanceOf(ObservationUnavailableException.class);
          assertThat(completedAtNanos.get())
              .as(
                  "the protected observation caller returns by its original three-second cutoff plus 650 ms")
              .isLessThanOrEqualTo(cutoffNanos + TimeUnit.MILLISECONDS.toNanos(650));
          assertThat(Duration.ofNanos(elapsedNanos.get()))
              .as("blocked observation caller elapsed time remains within its cutoff allowance")
              .isLessThanOrEqualTo(Duration.ofMillis(3_650));
          // The poll confirms that the exact backend stopped while the table remains locked.
          // The caller timestamps above measure the original operation deadline.
          retirement.get(5, TimeUnit.SECONDS);
        }
      }
      org.awaitility.Awaitility.await()
          .atMost(Duration.ofSeconds(5))
          .ignoreException(ObservationUnavailableException.class)
          .untilAsserted(() ->
              assertThat(
                      proof
                          .receiver
                          .observeForRegionOwnerTransfer(
                              id, captured.getFirst().ordinal(), proof.clock.millis() + 500L)
                          .regionOwnerTransferContext()
                          .transferId())
                  .isEqualTo(id));
    }
  }

  @Test
  void originalCapacityExecutionRefusesForgedInitialAuthorizationAndTerminalEvidence()
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      byte[] forgedReadback = {1};
      for (String status : List.of("AUTHORIZED", "COMMITTED", "CLOSED", "INSTALL_DISPATCHED")) {
        byte[] readback = "AUTHORIZED".equals(status) ? null : forgedReadback;
        assertThatThrownBy(() -> proof.insertExecution(proof.execution, status, readback))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining(
                "Original NEW capacity execution cannot start with an authorization or terminal"
                    + " proof");
      }
      assertThat(proof.executionState(proof.execution)).isNull();
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);

      proof.seedUndeliveredDispatch(proof.execution);
      assertThat(proof.executionState(proof.execution)).isEqualTo("INSTALL_DISPATCHED");
      assertThat(proof.physicalExecutionExists(proof.execution)).isFalse();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void firstFenceReceiptRequiresApplyIssuanceInAnEarlierCommittedTransaction(boolean savepoint)
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.insertRawFrozenTransfer(proof.sql);
      proof.insertRawTransferItem(proof.sql, id, 0);
      String incarnation = "sha256:" + "a".repeat(64);
      UUID nonce = UUID.randomUUID();
      proof.sql.execute(
          "UPDATE game_session_region_owner_transfer SET incarnation_digest=? WHERE transfer_id=?",
          incarnation,
          id);
      String update = "UPDATE game_session_region_owner_transfer_item SET ";
      assertThat(
              proof.sql.execute(
                  update
                      + "fence_dispatch_id=?,fence_dispatch_incarnation=?,fence_prepare_ids=ARRAY[]::uuid[]"
                      + " WHERE transfer_id=?",
                  UUID.randomUUID(),
                  incarnation,
                  id))
          .isEqualTo(1);
      String emptyPreparation = proof.itemImage(id);
      assertThatThrownBy(() ->
              proof.sql.execute(
                  update + "fence_prepare_ids=?::uuid[] WHERE transfer_id=?",
                  "[0:0]={" + nonce + "}",
                  id))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Historical or sealed dispatch cannot be rearmed");
      assertThat(proof.itemImage(id)).isEqualTo(emptyPreparation);
      assertThat(
              proof.sql.execute(
                  update + "fence_prepare_ids=ARRAY[?]::uuid[] WHERE transfer_id=?", nonce, id))
          .isEqualTo(1);
      assertThat(proof.sql.execute(update + "fence_prepare_seal=? WHERE transfer_id=?", nonce, id))
          .isEqualTo(1);

      String issue = update + "fence_apply_issued=true WHERE transfer_id=?";
      String retain =
          update
              + "fence_readback=?,incarnation_digest=?,before_payload_digest=?,after_payload_digest=?"
              + " WHERE transfer_id=?";
      byte[] readback = {1};
      String prepared = proof.itemImage(id);
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                var tx = DSL.using(configuration);
                if (savepoint) tx.execute("SAVEPOINT apply_issuance");
                assertThat(tx.execute(issue, id)).isEqualTo(1);
                if (savepoint) tx.execute("RELEASE SAVEPOINT apply_issuance");
                tx.execute(retain, readback, incarnation, incarnation, incarnation, id);
              }))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Effect retention requires previously committed apply issuance");
      assertThat(proof.itemImage(id)).isEqualTo(prepared);

      assertThat(proof.sql.execute(issue, id)).isEqualTo(1);
      assertThatThrownBy(() ->
              proof.sql.execute(update + "fence_apply_issuance_xid=NULL WHERE transfer_id=?", id))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Apply issuance transaction is SQL-owned and immutable");
      assertThat(proof.sql.execute(retain, readback, incarnation, incarnation, incarnation, id))
          .isEqualTo(1);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT fence_readback FROM game_session_region_owner_transfer_item"
                          + " WHERE transfer_id=?",
                      id)
                  .get("fence_readback", byte[].class))
          .isEqualTo(readback);
    }
  }

  @Test
  void resumedFenceReceiptCannotChangeDispatchedStorageIncarnation() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.insertRawFrozenTransfer(proof.sql);
      proof.insertRawTransferItem(proof.sql, id, 0);
      String dispatchSql =
          "UPDATE game_session_region_owner_transfer_item"
              + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?,"
              + " fence_prepare_ids=ARRAY[]::uuid[] WHERE transfer_id=?";
      UUID dispatch = UUID.randomUUID();
      long deadline = transferDeadline();
      var before =
          proof.transfers.within(
              deadline, budget -> proof.receiver.observeForRegionOwnerTransfer(id, 0, budget));
      String observed = before.incarnationDigest();
      String changed = "sha256:" + "b".repeat(64);
      assertThatThrownBy(() -> proof.sql.execute(dispatchSql, dispatch, observed, id))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("exact bound incarnation");
      proof.sql.execute(
          "UPDATE game_session_region_owner_transfer SET incarnation_digest=? WHERE transfer_id=?",
          observed,
          id);
      assertThatThrownBy(() -> proof.sql.execute(dispatchSql, dispatch, changed, id))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("exact bound incarnation");
      proof.transfers.within(
          transferDeadline(),
          budget -> {
            var item = proof.transfers.page(id, -1).getFirst();
            var current = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var exactDispatch = proof.transfers.fenceDispatch(item, current);
            // Complete the normal physical submission while leaving the SQL readback unretained.
            proof
                .capacity(proof.sql)
                .forTransferBudget(budget)
                .fenceForTransfer(item, exactDispatch, budget.absoluteDeadlineMillis());
            return null;
          });
      String dispatched = proof.itemImage(id);
      assertThat(dispatched).contains("\"fence_apply_issued\": true", "\"fence_readback\": null");
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                var transaction = DSL.using(configuration);
                var round = UUID.randomUUID();
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer SET verification_round=? WHERE transfer_id=?",
                    round,
                    id);
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item SET fence_readback=?,incarnation_digest=?,before_payload_digest=?,after_payload_digest=?,verified_round=? WHERE transfer_id=?",
                    new byte[] {1},
                    changed,
                    changed,
                    changed,
                    round,
                    id);
              }))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Transfer receipt differs from the bound parent incarnation");
      assertThat(proof.itemImage(id)).isEqualTo(dispatched);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                      id)
                  .get(0, String.class))
          .isEqualTo("FROZEN");
    }
  }

  @Test
  void laterReceiptOnlyItemMustMatchTheRetainedOriginalDispatchIncarnation() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID originalId = proof.begin();
      proof.captureAndFence(originalId);
      proof.verifyPage(originalId);
      proof.transfers.within(
          transferDeadline(), ignored -> proof.transfers.finishVerification(originalId));
      var installed = proof.install(originalId);
      String original = proof.itemImage(originalId);
      var dispatch =
          proof.sql.fetchSingle(
              "SELECT fence_dispatch_id, fence_dispatch_incarnation"
                  + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
              originalId);
      assertThat(dispatch.get("fence_dispatch_id", UUID.class)).isNotNull();
      String incarnation = dispatch.get("fence_dispatch_incarnation", String.class);
      assertThat(incarnation).isNotBlank();

      UUID laterId = proof.insertRawFrozenTransfer(proof.sql, proof.scope, installed);
      proof.insertRawTransferItem(proof.sql, laterId, 0);
      String enrolled = proof.itemImage(laterId);
      String pin =
          "UPDATE game_session_region_owner_transfer SET incarnation_digest=? WHERE transfer_id=?";
      String retain =
          "UPDATE game_session_region_owner_transfer_item later SET"
              + " fence_readback=original.fence_readback,incarnation_digest=?,"
              + " before_payload_digest=original.before_payload_digest,"
              + " after_payload_digest=original.after_payload_digest"
              + " FROM game_session_region_owner_transfer_item original"
              + " WHERE later.transfer_id=? AND original.transfer_id=?";
      String changed = "sha256:" + "0".repeat(64);
      assertThat(changed).isNotEqualTo(incarnation);
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration -> {
                var transaction = DSL.using(configuration);
                transaction.execute(pin, changed, laterId);
                transaction.execute(retain, changed, laterId, originalId);
              }))
          // A changed incarnation is not an exact earlier receipt, so it cannot carry forward.
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("requires a recorded dispatch or an earlier exact receipt");
      assertThat(proof.itemImage(laterId)).isEqualTo(enrolled);

      proof.sql.transaction(configuration -> {
        var transaction = DSL.using(configuration);
        assertThat(transaction.execute(pin, incarnation, laterId)).isEqualTo(1);
        assertThat(transaction.execute(retain, incarnation, laterId, originalId)).isEqualTo(1);
      });
      var receipt =
          proof.sql.fetchSingle(
              "SELECT fence_dispatch_id, incarnation_digest, fence_readback"
                  + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
              laterId);
      assertThat(receipt.get("fence_dispatch_id", UUID.class)).isNull();
      assertThat(receipt.get("incarnation_digest", String.class)).isEqualTo(incarnation);
      assertThat(receipt.get("fence_readback", byte[].class)).isNotEmpty();
      assertThat(proof.itemImage(originalId)).isEqualTo(original);
      assertThat(proof.currentOwner()).isEqualTo(installed);
    }
  }

  @Test
  void committedFenceDispatchKeepsItsParentIncarnationAfterOwnerReload() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      long deadline = transferDeadline();
      var dispatch =
          proof.transfers.within(
              deadline,
              budget ->
                  proof.transfers.fenceDispatch(
                      item, proof.receiver.observeForRegionOwnerTransfer(id, 0, budget)));
      assertThat(dispatch.receiptId()).isNotNull();
      String incarnation = dispatch.incarnationDigest();
      assertThat(incarnation).isNotBlank();
      String dispatched = proof.itemImage(id);
      String pinned = proof.transferImage(id);
      assertThat(pinned).contains(incarnation);

      proof.recreateTransferOwners();
      var reloaded =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.page(id, -1).getFirst());
      long reloadDeadline = transferDeadline();
      var retained =
          proof.transfers.within(
              reloadDeadline,
              budget ->
                  proof.transfers.fenceDispatch(
                      reloaded, proof.receiver.observeForRegionOwnerTransfer(id, 0, budget)));
      assertThat(retained.receiptId()).isEqualTo(dispatch.receiptId());
      assertThat(retained.incarnationDigest()).isEqualTo(incarnation);
      String changed = "sha256:" + "0".repeat(64);
      assertThat(changed).isNotEqualTo(incarnation);
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer SET incarnation_digest=?"
                      + " WHERE transfer_id=?",
                  changed,
                  id))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Region transfer source and completed custody are immutable");
      assertThat(proof.transferImage(id)).isEqualTo(pinned);
      assertThat(proof.itemImage(id)).isEqualTo(dispatched);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
    }
  }

  @Test
  void terminalTransferCompletionRequiresItsExactInstalledSuccessor() throws Exception {
    try (var proof = new TransferSqlProof()) {
      // Decision A: settle the fixture's undispatched precharge so the freeze may proceed.
      proof.settle(proof.execution, UUID.randomUUID());
      UUID id = proof.insertRawFrozenTransfer(proof.sql);
      String frozen = proof.transferImage(id);
      String successor = "terminal-successor";
      String lease = "e".repeat(64);
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration ->
                  CanonicalGameplayRegionOwnerTransferRepository.completeTerminalOnly(
                      DSL.using(configuration),
                      proof.prior,
                      successor,
                      proof.prior.executorFence().longValueExact() + 1,
                      lease)))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasStackTraceContaining(
              "Region transfer completion lacks its exact installed successor");
      assertThat(proof.transferImage(id)).isEqualTo(frozen);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);

      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_runtime_status SET owner_service=?"
                      + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?",
                  "other-owner-service",
                  proof.scope.tenantId(),
                  proof.scope.gameInstanceId(),
                  proof.scope.regionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Region owner replacement requires an advancing executor fence");
      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_runtime_status"
                      + " SET owner_service=?, executor_fence=?"
                      + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?",
                  "other-owner-service",
                  proof.prior.executorFence().longValueExact() + 1,
                  proof.scope.tenantId(),
                  proof.scope.gameInstanceId(),
                  proof.scope.regionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Region transfer must complete with owner installation");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);

      var installed = proof.rawCompleteAndInstall(id, successor, lease);
      assertThat(installed.ownerService()).isEqualTo("game-session-service");
      assertThat(installed.ownerInstanceId()).isEqualTo(successor);
      assertThat(installed.leaseTokenCorrelation()).isEqualTo(lease);
      assertThat(proof.currentOwner()).isEqualTo(installed);
    }
  }

  @Test
  void rawOwnerReplacementCannotSkipFrozenIncompleteOrChangedExactTransfer() throws Exception {
    try (var proof = new TransferSqlProof()) {
      assertThatThrownBy(() ->
              proof.sql.transaction(configuration ->
                  CanonicalGameplayRegionOwnerTransferRepository.completeTerminalOnly(
                      DSL.using(configuration),
                      proof.prior,
                      "unretained-terminal-successor",
                      proof.prior.executorFence().longValueExact() + 1,
                      "e".repeat(64))))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Normal region owner transfer is held");
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      proof.seedUndeliveredDispatch(proof.execution);
      // Leave the independent origin uncharged and exercise that guard before freezing its region.
      var lateExecution = proof.newIndependentControlledOriginExecution();
      String original = proof.originalImage();
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThatThrownBy(
              () -> proof.insertRawExecution(proof.sql, lateExecution, "INSTALL_DISPATCHED", null))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getServerErrorMessage().getMessage())
                    .isEqualTo("Exact retained capacity evidence charge required");
              });
      assertThat(proof.originalImage()).isEqualTo(original);
      assertSqlGuard(() -> proof.rawReplaceOwner("unretained-successor", "e".repeat(64)));
      String forgedOwner = "forged-successor";
      String forgedLease = "e".repeat(64);
      long forgedFence =
          proof
              .sql
              .fetchSingle("SELECT nextval('game_session_region_executor_fence_seq')")
              .get(0, Long.class);
      for (String state : List.of("COMPLETED", "FROZEN")) {
        boolean completed = "COMPLETED".equals(state);
        assertThatThrownBy(() ->
                proof.sql.execute(
                    "INSERT INTO game_session_region_owner_transfer"
                        + " (transfer_id,tenant_id,game_instance_id,region_id,region_epoch,old_owner_id,old_owner_fence,"
                        + " old_lease_correlation,source_digest,intent_digest,state,incarnation_digest,verification_round,"
                        + " verification_cursor,verification_complete,new_owner_id,new_owner_fence,new_lease_correlation)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,true,?,?,?)",
                    UUID.randomUUID(),
                    proof.scope.tenantId(),
                    proof.scope.gameInstanceId(),
                    proof.scope.regionId(),
                    proof.prior.regionEpoch(),
                    proof.prior.ownerInstanceId(),
                    proof.prior.executorFence().longValueExact(),
                    proof.prior.leaseTokenCorrelation(),
                    "sha256:" + "b".repeat(64),
                    "sha256:" + "c".repeat(64),
                    state,
                    "sha256:" + "a".repeat(64),
                    UUID.randomUUID(),
                    0L,
                    completed ? forgedOwner : null,
                    completed ? forgedFence : null,
                    completed ? forgedLease : null))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining("Region transfer must start as a clean frozen intent");
      }
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_runtime_status SET"
                  + " owner_instance_id=?,executor_fence=?,lease_token_correlation=? WHERE"
                  + " tenant_id=? AND game_instance_id=? AND region_id=?",
              forgedOwner,
              forgedFence,
              forgedLease,
              proof.scope.tenantId(),
              proof.scope.gameInstanceId(),
              proof.scope.regionId()));
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      UUID id = proof.begin();
      // Require the frozen-region refusal itself; the unresolved-execution guard shares 23514.
      assertThatThrownBy(() -> proof.rawReplaceOwner("frozen-successor", "e".repeat(64)))
          .hasMessageContaining("Region transfer must complete with owner installation");
      proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id));
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer SET state='COMPLETED',"
                  + " new_owner_id='forged-successor',new_owner_fence=?,new_lease_correlation=?,"
                  + " incarnation_digest=?,verification_round=?,verification_complete=true"
                  + " WHERE transfer_id=?",
              proof.prior.executorFence().longValueExact() + 1,
              "e".repeat(64),
              "sha256:" + "a".repeat(64),
              UUID.randomUUID(),
              id));
      assertThat(proof.originalImage()).isEqualTo(original);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      proof.captureAndFence(id);
      proof.verifyPage(id);
      proof.transfers.within(transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      var installed = proof.install(id);
      String completed = proof.transferImage(id);
      assertSqlGuard(() -> proof.rawReplaceOwner("different-successor", "f".repeat(64)));
      var newCharge = proof.newControlledExecution();
      assertThatThrownBy(() -> proof.retainExactChargeForControlledSeed(newCharge))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Capacity send boundary requires the exact current selected owner");
      assertThatThrownBy(
              () -> proof.insertRawExecution(proof.sql, lateExecution, "INSTALL_DISPATCHED", null))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Region dispatch requires the exact current selected owner");
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(proof.transferImage(id)).isEqualTo(completed);
    }
  }

  @Test
  void lostFenceDispatchReplyRecoversOnlyItsPhysicalWitnessAndCannotRecreateIt() throws Exception {
    try (var proof = new TransferSqlProof();
        var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      long deadline = transferDeadline();
      proof.transfers.within(
          deadline,
          budget -> {
            var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
            var dispatch = proof.transfers.fenceDispatch(item, before);
            var competing = proof.transfers.fenceDispatch(item, before);
            assertThat(competing.hasReceipt(item)).isTrue();
            var owner = proof.capacity(proof.sql).forTransferBudget(budget);
            owner.fenceForTransfer(item, dispatch, deadline);
            return null;
          });
      assertThat(proof.itemImage(id)).contains("\"fence_readback\": null");
      proof.recreateTransferOwners();
      proof.fence(item);
      proof.verifyPage(id);
      proof.transfers.within(transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      var installed = proof.install(id);
      String receipt = proof.itemImage(id);
      String completion = proof.transferImage(id);
      byte[] receiptKey =
          ascii(
              "session:game:capacity-transfer-receipt:{"
                  + item.assignment().tenantGameplayTag()
                  + "}:"
                  + item.execution().request().admissionAttemptId());
      var commands = connection.sync();
      assertThat(commands.hget(receiptKey, ascii("state"))).isEqualTo(ascii("APPLIED"));
      assertThat(
              proof.coordinator.recoverCompleted(
                  id,
                  installed.ownerInstanceId(),
                  installed.leaseTokenCorrelation(),
                  transferDeadline()))
          .isEqualTo(installed);
      proof.losePhysicalExecution(item.execution());
      assertThatThrownBy(() ->
              proof.coordinator.recoverCompleted(
                  id,
                  installed.ownerInstanceId(),
                  installed.leaseTokenCorrelation(),
                  transferDeadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity execution is indeterminate");
      assertThat(commands.hget(receiptKey, ascii("state"))).isEqualTo(ascii("APPLIED"));
      assertThat(proof.physicalExecutionExists(item.execution())).isFalse();
      assertThat(proof.currentOwner()).isEqualTo(installed);
      assertThat(proof.transferImage(id)).isEqualTo(completion);
      assertThat(proof.itemImage(id)).isEqualTo(receipt);
    }
  }

  @Test
  void newFenceDispatchRequiresAnExplicitPreparationProtocol() throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      long deadline = transferDeadline();
      var item =
          proof.transfers.within(deadline, ignored -> proof.transfers.capture(id).getFirst());
      var before =
          proof.transfers.within(
              deadline,
              budget -> proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget));
      assertThat(
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer SET incarnation_digest=? WHERE transfer_id=?",
                  before.incarnationDigest(),
                  id))
          .isEqualTo(1);
      String unarmed = proof.itemImage(id);

      assertThatThrownBy(() ->
              proof.sql.execute(
                  "UPDATE game_session_region_owner_transfer_item"
                      + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?"
                      + " WHERE transfer_id=? AND target_ordinal=?",
                  UUID.randomUUID(),
                  before.incarnationDigest(),
                  id,
                  item.ordinal()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      assertThat(proof.itemImage(id)).isEqualTo(unarmed);

      proof.fence(item);
      assertThat(proof.itemImage(id))
          .contains("\"fence_apply_issued\": true")
          .doesNotContain("\"fence_prepare_ids\": null", "\"fence_readback\": null");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void interruptedForwardReceiptRecoversExactTerminalProofWithoutReapplying(boolean committed)
      throws Exception {
    try (var proof = new TransferSqlProof();
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                proof.admission.candidate(), proof.clock);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(proof.execution)) {
      var account = proof.controlledAccountOpen();
      var issuer = proof.issuerOpen();
      proof.authorizeAccountSend(proof.execution);
      proof
          .capacity(proof.sql)
          .authorize(
              proof.admission, template, account, issuer, proof.execution, transferDeadline());
      var finalOwner =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
              proof.redis, proof.scripts, proof.clock, proof.tags);
      var assignment = proof.tags.assignmentForTransition(proof.execution.transitionId());
      if (!committed) {
        finalOwner.closeCapacityExecutionOnce(
            proof.execution, proof.admission.candidate(), assignment, transferDeadline());
      }
      try (var physicalCommit =
          committed
              ? new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      proof.redis, proof.scripts, proof.clock, proof.tags)
                  .finalizeOriginalNewOnce(
                      proof.admission,
                      template,
                      account,
                      issuer,
                      proof.execution,
                      transferDeadline())
              : null) {
        UUID id = proof.begin();
        long deadline = transferDeadline();
        var item =
            proof.transfers.within(deadline, ignored -> proof.transfers.capture(id).getFirst());
        long terminalCode =
            committed
                ? CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                    .CAPACITY_EXECUTION_COMMITTED_OBSERVED
                : CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                    .CAPACITY_EXECUTION_CLOSED_OBSERVED;
        proof.transfers.within(
            deadline,
            budget -> {
              var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
              var dispatch = proof.transfers.fenceDispatch(item, before);
              var scoped =
                  new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      proof.redis,
                      proof.scripts,
                      proof.clock,
                      proof.tags.withCapacityExecutionDsl(budget.sql(proof.sql)),
                      () ->
                          CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                              proof.redis, budget),
                      budget::remainingMillis,
                      budget::awaitAsyncClose);
              var prepared =
                  scoped.prepareTransferReceipt(
                      item.execution(), item.candidate(), item.assignment(), dispatch, deadline);
              dispatch.seal(prepared);
              assertThat(
                      scoped.applyTransferReceipt(
                          item.execution(),
                          item.candidate(),
                          item.assignment(),
                          dispatch,
                          deadline))
                  .isEqualTo(terminalCode);
              // End after the actual terminal receipt, before the receiving owner retains SQL.
              return null;
            });
        assertThat(proof.executionState(proof.execution)).isEqualTo("AUTHORIZED");
        assertThat(proof.itemImage(id))
            .contains("\"fence_apply_issued\": true", "\"fence_readback\": null");
        UUID retainedDispatch =
            proof
                .sql
                .fetchSingle(
                    "SELECT fence_dispatch_id FROM game_session_region_owner_transfer_item WHERE"
                        + " transfer_id=?",
                    id)
                .get("fence_dispatch_id", UUID.class);
        assertThat(retainedDispatch).isNotNull();
        proof.recreateTransferOwners();
        var completed =
            List.of(
                new java.util.concurrent.CompletableFuture<ReceiptAction>(),
                new java.util.concurrent.CompletableFuture<ReceiptAction>());
        var commands = new java.util.concurrent.atomic.AtomicInteger();
        var observedRedis = org.mockito.Mockito.mock(io.lettuce.core.RedisClient.class);
        org.mockito.Mockito.when(observedRedis.connect(ByteArrayCodec.INSTANCE))
            .thenAnswer(ignored ->
                observingReceiptConnection(
                    proof.redis.connect(ByteArrayCodec.INSTANCE),
                    completed,
                    commands,
                    terminalCode));
        var recovered =
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                proof.sql, observedRedis, proof.scripts, proof.clock, proof.tags);
        long recoveryDeadline = transferDeadline();
        proof.transfers.within(
            recoveryDeadline,
            budget -> {
              var before = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
              var dispatch = proof.transfers.fenceDispatch(item, before);
              var actual =
                  recovered
                      .forTransferBudget(budget)
                      .fenceForTransfer(item, dispatch, recoveryDeadline);
              var after = proof.receiver.observeForRegionOwnerTransfer(id, item.ordinal(), budget);
              proof.transfers.retainFence(item, actual, before, after);
              return null;
            });
        for (var observed : completed) {
          assertThat(observed.get(2, java.util.concurrent.TimeUnit.SECONDS))
              .isEqualTo(ReceiptAction.OBSERVE);
        }
        assertThat(commands.get()).isEqualTo(2);
        assertThat(proof.itemImage(id))
            .contains(retainedDispatch.toString())
            .doesNotContain("\"fence_readback\": null");
        assertThat(proof.executionState(proof.execution))
            .isEqualTo(committed ? "COMMITTED" : "CLOSED");
        proof.verifyPage(id);
        boolean verified =
            proof.transfers.within(
                transferDeadline(), ignored -> proof.transfers.finishVerification(id));
        assertThat(verified).isTrue();
        assertThat(proof.install(id).executorFence()).isGreaterThan(proof.prior.executorFence());
      }
    }
  }

  @Test
  void recreatedRepositoryRetainsLostFenceReplyAndImmutableOriginalReceiptsAndCompletion()
      throws Exception {
    try (var proof = new TransferSqlProof()) {
      proof.seedUndeliveredDispatch(proof.execution);
      UUID id = proof.begin();
      var item =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(id).getFirst());
      String original = proof.originalImage();
      assertThatThrownBy(
              () -> {
                proof.fence(item);
                // The SQL receipt has committed, but the caller did not receive its result.
                throw new IllegalStateException("Controlled lost retained fence reply");
              })
          .hasMessage("Controlled lost retained fence reply");
      String receipt = proof.itemImage(id);
      proof.recreateTransferOwners();
      assertThat(proof.begin()).isEqualTo(id);
      var replay =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.page(id, -1).getFirst());
      assertThat(replay.execution().canonicalBytes())
          .containsExactly(item.execution().canonicalBytes());
      proof.fence(replay);
      assertThat(proof.itemImage(id)).isEqualTo(receipt);
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_original_new_capacity_execution SET"
                  + " selected_owner_id='changed' WHERE execution_digest=?",
              proof.execution.digest()));
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer SET intent_digest=? WHERE"
                  + " transfer_id=?",
              "sha256:" + "f".repeat(64),
              id));
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer_item SET canonical_execution=? WHERE"
                  + " transfer_id=?",
              "changed-original".getBytes(StandardCharsets.UTF_8),
              id));
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer_item SET fence_readback=? WHERE"
                  + " transfer_id=?",
              "changed-readback".getBytes(StandardCharsets.UTF_8),
              id));
      for (String table :
          List.of(
              "game_session_original_new_capacity_execution",
              "game_session_region_owner_transfer",
              "game_session_region_owner_transfer_item")) {
        assertSqlGuard(() -> proof.sql.execute("DELETE FROM " + table));
        assertSqlGuard(() -> proof.sql.execute("TRUNCATE TABLE " + table + " CASCADE"));
      }
      assertThat(proof.originalImage()).isEqualTo(original);
      assertThat(proof.itemImage(id)).isEqualTo(receipt);
      proof.verifyPage(id);
      proof.transfers.within(transferDeadline(), ignored -> proof.transfers.finishVerification(id));
      var installed = proof.install(id);
      String completion = proof.transferImage(id);
      proof.recreateTransferOwners();
      assertThat(proof.transfers.readCurrent(id, 0).controlState()).isEqualTo("COMPLETED");
      assertThat(proof.transfers.readCurrent(id, 0).completionDigest()).isNotBlank();
      assertThatThrownBy(() ->
              proof.transfers.within(transferDeadline(), ignored -> proof.transfers.capture(id)))
          .isInstanceOf(IllegalStateException.class);
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer SET new_owner_id='changed-successor'"
                  + " WHERE transfer_id=?",
              id));
      assertSqlGuard(() ->
          proof.sql.execute(
              "UPDATE game_session_region_owner_transfer_item SET verified_round=? WHERE"
                  + " transfer_id=?",
              UUID.randomUUID(),
              id));
      assertThat(proof.transferImage(id)).isEqualTo(completion);
      assertThat(proof.originalImage()).isEqualTo(original);
      assertThat(proof.currentOwner()).isEqualTo(installed);
    }
  }
}
