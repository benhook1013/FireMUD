package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.ExecuteContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayOriginalNewRegionHandoffIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false,false",
    "false,true",
    "true,false",
    "true,true"
  })
  void exactAbortedOriginalCompletesSameTransferBeforeAndAfterCapture(
      boolean abortAfterCapture, boolean originalReservationExpired) throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    Clock transferClock =
        originalReservationExpired ? Clock.offset(CLOCK, Duration.ofHours(1)) : CLOCK;
    if (originalReservationExpired)
      assertThat(controlledCapacity.reservation().expiresAt()).isBefore(transferClock.instant());
    var repository =
        new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), transferClock, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture(transferClock)
            .receiver(repository, tags);
    var capacity =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(), ownerClient, catalog, transferClock, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), transferClock, repository, capacity, receiver);
    UUID transferId = null;
    String capturedIntent = null;
    if (abortAfterCapture) {
      transferId =
          repository.within(
              transferClock.millis() + 5000L,
              ignored -> repository.begin(original.source, original.status));
      UUID capturedId = transferId;
      var captured =
          repository.within(
              transferClock.millis() + 5000L, ignored -> repository.capture(capturedId));
      assertThat(captured).hasSize(1);
      capturedIntent =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT intent_digest FROM game_session_region_owner_transfer WHERE"
                      + " transfer_id=?",
                  capturedId)
              .get(0, String.class);
      assertThat(capturedIntent).isNotBlank();
    }
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
    byte[] candidate = admin.get(ascii(installation.sessionKey()));
    UUID resumed =
        transfer.advanceWithSuccessorGrant(
            original.source,
            original.status,
            transferClock.millis() + 5000L,
            null,
            budget -> budget.check());
    if (transferId != null) assertThat(resumed).isEqualTo(transferId);
    String intent =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT intent_digest FROM game_session_region_owner_transfer WHERE transfer_id=?",
                resumed)
            .get(0, String.class);
    if (abortAfterCapture) assertThat(intent).isEqualTo(capturedIntent);
    // Real expiry of the incumbent Redis lease, followed by actual grant acquisition and protected
    // installation.
    admin.pexpire(ascii(original.grant.key()), 0);
    boolean useNativeHandoff = abortAfterCapture || originalReservationExpired;
    var installed =
        useNativeHandoff
            ? resumeAbortedOriginalWithLeaseOwner(transfer, original, transferClock)
            : installAbortedTransferSuccessor(transfer, original, resumed, transferClock);
    assertThat(installed.ownerInstanceId())
        .isEqualTo(useNativeHandoff ? "final-owner-handoff" : "aborted-original-successor");
    assertThat(installed.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(installed);
    var completed =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT transfer_id,intent_digest,state FROM game_session_region_owner_transfer");
    assertThat(completed.get("transfer_id", UUID.class)).isEqualTo(resumed);
    assertThat(completed.get("intent_digest", String.class)).isEqualTo(intent);
    assertThat(completed.get("state", String.class)).isEqualTo("COMPLETED");
    assertThat(
            receiver
                .observeForRegionOwnerTransfer(resumed, 0, transferClock.millis() + 5000L)
                .regionOwnerTransferContext()
                .controlState())
        .isEqualTo("COMPLETED");
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidate);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_canonical_binding_transition WHERE"
                        + " transition_id=?",
                    fixture.transitionId())
                .get(0, String.class))
        .isEqualTo("ABORTED");
    assertThatThrownBy(() -> tags.assignmentForTransition(fixture.transitionId()))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThatThrownBy(() ->
            capacity.readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    String terminalRows = sqlImage();
    assertThatThrownBy(() ->
            transfer.advanceWithSuccessorGrant(
                original.source,
                original.status,
                transferClock.millis() + 5000L,
                null,
                budget -> budget.check()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(terminalRows);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "binding", "ttl"})
  void abortedTransferCannotInstallWithMissingOrChangedRetainedFence(String fault)
      throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    UUID id =
        transfer.advanceWithSuccessorGrant(
            original.source, original.status, deadline(), null, budget -> budget.check());
    byte[] key = ascii(capacityKey(assignment));
    assertThat(admin.dump(key))
        .as("the current capacity fence exists before the fixture fault")
        .isNotNull();
    assertThat(admin.hget(key, ascii("binding")))
        .as("the retained current capacity fence has its binding identity")
        .isNotEmpty();
    assertThat(admin.pttl(key))
        .as("the retained current capacity fence is persistent before the fixture fault")
        .isEqualTo(-1L);
    if (fault.equals("missing")) admin.del(java.util.List.of(key).toArray(byte[][]::new));
    else if (fault.equals("binding")) admin.hset(key, ascii("binding"), ascii("changed"));
    else admin.pexpire(key, 60_000L);
    if (fault.equals("missing")) {
      assertThat(admin.type(key)).isEqualTo("none");
    } else if (fault.equals("binding")) {
      assertThat(admin.hget(key, ascii("binding"))).containsExactly(ascii("changed"));
    } else {
      assertThat(admin.pttl(key)).isBetween(1L, 60_000L);
    }
    byte[] altered =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key);
    String retained = sqlImage();
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThatThrownBy(() -> installAbortedTransferSuccessor(transfer, original, id, CLOCK))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Original NEW capacity execution is indeterminate")
        .hasNoCause()
        .hasStackTraceContaining(
            CanonicalGameplayOriginalNewCapacityExecutionOwner.class.getName()
                + ".readTransferFence");
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT state FROM game_session_region_owner_transfer")
                .get(0, String.class))
        .isEqualTo("FROZEN");
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
        .containsExactly(altered);
  }

  @Test
  void authorizedUnknownHandoffKeepsOriginalCandidateAndRefusesCompletedMutation()
      throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    byte[] candidate = admin.get(ascii(installation.sessionKey()));
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    assertThatThrownBy(() -> replaceRegionOwner("unproved-successor"))
        .isInstanceOf(IllegalStateException.class);
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            original,
            sources.resolver,
            transfer,
            deadline());
    UUID transferId =
        fixture
            .dsl()
            .fetchSingle("SELECT transfer_id FROM game_session_region_owner_transfer")
            .get(0, UUID.class);
    var completed = receiver.observeForRegionOwnerTransfer(transferId, 0, deadline());
    assertThat(completed.regionOwnerTransferContext().controlState()).isEqualTo("COMPLETED");
    var namespaceCustody =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT i.workload_namespace, b.entity_workload_namespace"
                    + " FROM game_session_region_owner_transfer_item i"
                    + " JOIN game_session_original_new_capacity_execution e"
                    + " ON e.execution_digest=i.execution_digest"
                    + " JOIN game_session_canonical_binding_region_bridge_obligation b"
                    + " ON b.transition_id=e.transition_id"
                    + " WHERE i.transfer_id=? AND b.transition_id=?",
                transferId,
                original.transitionId);
    assertThat(namespaceCustody.get("workload_namespace", String.class))
        .isNotBlank()
        .isEqualTo(namespaceCustody.get("entity_workload_namespace", String.class));
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidate);
    assertThatThrownBy(
            () -> repository.within(deadline(), ignored -> repository.capture(transferId)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(successor.status.ownerInstanceId()).isEqualTo("final-owner-handoff");
  }

  @Test
  void completedTransferResumesOnlyWithTheSameLivePrivateGrant() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var failAfterCommit = new AtomicBoolean(true);
    var bridgeReads = new java.util.concurrent.atomic.AtomicInteger();
    var blockPostRenewalRead = new AtomicBoolean();
    var postRenewalReadEntered = new java.util.concurrent.CompletableFuture<Void>();
    var releasePostRenewalRead = new java.util.concurrent.CompletableFuture<Void>();
    var postRenewalReadExited = new java.util.concurrent.CompletableFuture<Void>();
    var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    var identity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "final-owner-handoff",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "controlled-test-image");
    CanonicalGameplayRegionIncarnationSource incarnation =
        scope -> {
          assertThat(scope).isEqualTo(original.incarnation.scope());
          if (failAfterCommit.get()) {
            var current = statusRepository.find(original.source).orElseThrow();
            if (current.executorFence().compareTo(original.status.executorFence()) > 0
                && current
                    .executorFence()
                    .equals(
                        statusRepository
                            .findTimelinePreparation(original.source)
                            .orElseThrow()
                            .executorFence())
                && failAfterCommit.compareAndSet(true, false)) {
              throw new IllegalStateException("Controlled post-marker verification failure");
            }
          }
          // The first bridge read precedes renewal. Stall the second read until explicitly
          // released.
          if (blockPostRenewalRead.get()
              && bridgeReads.incrementAndGet() == 2
              && blockPostRenewalRead.compareAndSet(true, false)) {
            postRenewalReadEntered.complete(null);
            try {
              releasePostRenewalRead.join();
            } finally {
              postRenewalReadExited.complete(null);
            }
          }
          return original.incarnation;
        };
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            incarnation,
            sources.resolver,
            identity,
            java.time.Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    var failure =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
            () ->
                successor.installForTransition(
                    null, original.transitionId, original.worldRequest, transfer, deadline()));
    assertThat(failAfterCommit).isFalse();
    var durable =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .find(original.source)
            .orElseThrow();
    assertThat(durable.executorFence()).isGreaterThan(original.status.executorFence());
    String transferByOriginalFence =
        "SELECT state, transfer_id FROM game_session_region_owner_transfer WHERE old_owner_fence=?";
    var completed =
        fixture.dsl().fetchSingle(transferByOriginalFence, original.status.executorFence());
    assertThat(completed.get("state", String.class)).isEqualTo("COMPLETED");
    var completedSql = sqlImage();
    long completedFenceSequence = regionFenceSequence();
    byte[] leaseKey = ascii(original.grant.key());
    byte[] retainedGrant = admin.get(leaseKey);
    long retainedGrantExpiry = admin.pexpiretime(leaseKey);
    assertThat(retainedGrant).isNotEmpty();
    assertThat(retainedGrantExpiry).isPositive();
    assertThatThrownBy(
            () -> successor.installForTransition(original.transitionId, original.worldRequest))
        .isInstanceOf(IllegalStateException.class);
    String beforeWorldTimeout = sqlImage();
    Map<String, String> beforeWorldTimeoutRedis = physicalImage();
    sources.withholdWorldRead =
        CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
            .PLACEMENT;
    long started = System.nanoTime();
    long cutoff = CLOCK.millis() + 1500;
    // Anchor the comparison just after the original wall cutoff; this is an upper bound,
    // not an additional operation budget.
    var latestDispatchedDeadline =
        io.grpc.Deadline.after(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
    assertThatThrownBy(() -> successor.resumeCompletedTransfer(failure, cutoff))
        .isInstanceOf(CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class)
        .cause()
        .isInstanceOfSatisfying(
            io.grpc.StatusRuntimeException.class,
            timeout ->
                assertThat(timeout.getStatus().getCode())
                    .isEqualTo(io.grpc.Status.Code.DEADLINE_EXCEEDED));
    assertThat(sources.withheldReadEntered.getCount()).isZero();
    assertThat(sources.dispatchedWorldReadDeadline).isNotNull();
    assertThat(sources.dispatchedWorldReadDeadline.compareTo(latestDispatchedDeadline))
        .isLessThanOrEqualTo(0);
    assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        .isLessThan(3500);
    assertThat(sqlImage()).isEqualTo(beforeWorldTimeout);
    assertThat(physicalImage()).isEqualTo(beforeWorldTimeoutRedis);
    sources.withholdWorldRead =
        CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
            .NONE;
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThat(regionFenceSequence()).isEqualTo(completedFenceSequence);
    assertThat(admin.get(leaseKey)).containsExactly(retainedGrant);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(retainedGrantExpiry);
    failAfterCommit.set(true);
    var interruptedRetry =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
            () -> successor.resumeCompletedTransfer(failure, deadline()));
    assertThat(failAfterCommit).isFalse();
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(retainedGrantExpiry);
    var recovered = successor.resumeCompletedTransfer(interruptedRetry, deadline());
    assertThat(recovered.status).isEqualTo(durable);
    assertThat(recovered.grant.tokenCorrelation()).isEqualTo(durable.leaseTokenCorrelation());
    assertThat(fixture.dsl().fetchSingle(transferByOriginalFence, original.status.executorFence()))
        .isEqualTo(completed);
    assertThat(fixture.dsl().fetchOne(transferByOriginalFence, durable.executorFence())).isNull();
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThat(regionFenceSequence()).isEqualTo(completedFenceSequence);
    assertThat(admin.get(leaseKey)).containsExactly(retainedGrant);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(retainedGrantExpiry);
    assertThat(successor.resumeCompletedTransfer(failure, deadline()).status).isEqualTo(durable);
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThat(regionFenceSequence()).isEqualTo(completedFenceSequence);
    assertThat(admin.get(leaseKey)).containsExactly(retainedGrant);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(retainedGrantExpiry);
    var restarted =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            incarnation,
            sources.resolver,
            new net.firedevops.firemud.common.runtime.RuntimeIdentity(
                "game-session-service",
                identity.serviceInstanceId(),
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-test-image"),
            java.time.Duration.ofSeconds(30),
            CLOCK);
    assertThatThrownBy(() -> restarted.resumeCompletedTransfer(failure, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionFenceSequence())
        .as("restarted missing-grant recovery refusal does not consume a fence")
        .isEqualTo(completedFenceSequence);
    // A new object with the same stable runtime identity may recover only this exact live,
    // SQL-correlated grant; the process-local pending continuation above remains unavailable.
    var liveGrantRecovery =
        restarted.installForTransition(
            null, original.transitionId, original.worldRequest, transfer, deadline());
    assertThat(admin.get(leaseKey)).containsExactly(retainedGrant);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(retainedGrantExpiry);
    assertThat(liveGrantRecovery.status).isEqualTo(durable);
    assertThat(liveGrantRecovery.grant.tokenCorrelation())
        .isEqualTo(recovered.grant.tokenCorrelation());
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThat(regionFenceSequence()).isEqualTo(completedFenceSequence);

    assertThat(restarted.currentBridgeContext(liveGrantRecovery).status()).isEqualTo(durable);
    var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try (AutoCloseable stopWorker =
        () -> {
          workers.shutdownNow();
          assertThat(workers.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }) {
      blockPostRenewalRead.set(true);
      var bridge = workers.submit(() -> restarted.currentBridgeContext(liveGrantRecovery));
      try (AutoCloseable releaseAndJoinRead =
          () -> {
            // If the callback claimed the gate, join it even if it had not signaled entry yet.
            boolean callbackClaimed = !blockPostRenewalRead.getAndSet(false);
            releasePostRenewalRead.complete(null);
            bridge.cancel(true);
            if (callbackClaimed) {
              postRenewalReadExited.get(2, java.util.concurrent.TimeUnit.SECONDS);
            }
          }) {
        postRenewalReadEntered.get(7, java.util.concurrent.TimeUnit.SECONDS);
        assertThatThrownBy(() -> bridge.get(7, java.util.concurrent.TimeUnit.SECONDS))
            .isInstanceOf(java.util.concurrent.ExecutionException.class)
            .hasCauseInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        assertThat(postRenewalReadExited).isNotDone();
      }
    }
    byte[] fenceKey = ascii(capacityKey(tags.assignmentForTransition(original.transitionId)));
    byte[] retainedFence = admin.dump(fenceKey);
    assertThat(retainedFence).isNotNull();
    assertThat(admin.pexpire(fenceKey, 0L)).isTrue();
    assertThatThrownBy(() ->
            restarted.installForTransition(
                liveGrantRecovery, original.transitionId, original.worldRequest))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(
            "CanonicalGameplayRegionOwnerTransferCoordinator.requireCompletedInventory");
    assertThatThrownBy(() -> restarted.currentBridgeContext(liveGrantRecovery))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(
            "CanonicalGameplayRegionOwnerTransferCoordinator.requireCompletedInventory");
    assertThatThrownBy(() ->
            restarted.installForTransition(
                null, original.transitionId, original.worldRequest, transfer, deadline()))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(
            "CanonicalGameplayRegionOwnerTransferCoordinator.requireCompletedInventory");
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThat(admin.restore(fenceKey, 0L, retainedFence)).isEqualTo("OK");

    admin.pexpire(leaseKey, 0);
    assertThatThrownBy(() -> successor.resumeCompletedTransfer(failure, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionFenceSequence())
        .as("missing-grant recovery refusal does not consume a fence")
        .isEqualTo(completedFenceSequence);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(durable);

    byte[] replacementToken = ascii(UUID.randomUUID().toString());
    assertThat(
            admin.set(leaseKey, replacementToken, io.lettuce.core.SetArgs.Builder.nx().px(30_000)))
        .isEqualTo("OK");
    byte[] liveReplacementGrant = admin.get(leaseKey);
    long replacementExpiry = admin.pexpiretime(leaseKey);
    assertThat(replacementExpiry).isPositive();
    assertThat(liveReplacementGrant).containsExactly(replacementToken);
    assertThatThrownBy(() -> successor.resumeCompletedTransfer(failure, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionFenceSequence())
        .as("foreign-grant recovery refusal does not consume a fence")
        .isEqualTo(completedFenceSequence);
    assertThat(admin.get(leaseKey))
        .as("refused recovery preserves the exact live replacement grant")
        .containsExactly(liveReplacementGrant);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(replacementExpiry);
    assertThat(sqlImage()).isEqualTo(completedSql);
    assertThatThrownBy(() ->
            restarted.installForTransition(
                null, original.transitionId, original.worldRequest, transfer, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionFenceSequence())
        .as("foreign-grant restarted-install refusal does not consume a fence")
        .isEqualTo(completedFenceSequence);
    assertThat(admin.get(leaseKey))
        .as("refused restarted installation preserves the exact live replacement grant")
        .containsExactly(replacementToken);
    assertThat(admin.pexpiretime(leaseKey)).isEqualTo(replacementExpiry);
    assertThat(sqlImage()).isEqualTo(completedSql);

    admin.pexpire(leaseKey, 0);
    var fresh =
        restarted.installForTransition(
            null, original.transitionId, original.worldRequest, transfer, deadline());
    assertThat(fresh.status.ownerInstanceId()).isEqualTo(durable.ownerInstanceId());
    assertThat(fresh.status.executorFence()).isGreaterThan(durable.executorFence());
    assertThat(fresh.grant.tokenCorrelation()).isNotEqualTo(recovered.grant.tokenCorrelation());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT state, transfer_id FROM game_session_region_owner_transfer WHERE"
                        + " transfer_id = ?",
                    completed.get("transfer_id", UUID.class)))
        .isEqualTo(completed);
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isEqualTo(2);
  }

  @Test
  void completedTransferRecoversExactAbortRetainedBeforeIndependentVerification() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var pinnedEvidence = inventory.readProvisionalCasEvidence(original.transitionId);
    var pinnedCandidate =
        inventory.readRegionTransferOriginalCandidate(original.transitionId, pinnedEvidence);
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var accountAbortedAfterInstall = new java.util.concurrent.atomic.AtomicBoolean();
    var observationSource =
        new CanonicalGameplayRegionOwnerTransferObservationSource() {
          @Override
          public Context readCurrent(
              UUID transferId,
              long targetOrdinal,
              CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
            var context = repository.readCurrent(transferId, targetOrdinal, budget);
            if ("COMPLETED".equals(context.controlState())
                && accountAbortedAfterInstall.compareAndSet(false, true)) {
              assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
            }
            return context;
          }

          @Override
          public CanonicalGameplayTenantGameplayTagRepository.Assignment readAssignment(
              CanonicalGameplayRegionOwnerTransferObservationSource.Context context,
              CanonicalGameplayTenantGameplayTagRepository sourceTags,
              CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
            return repository.readAssignment(context, sourceTags, budget);
          }
        };
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(observationSource, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    var identity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "final-owner-handoff",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "controlled-test-image");
    CanonicalGameplayRegionIncarnationSource incarnation =
        scope -> {
          assertThat(scope).isEqualTo(original.incarnation.scope());
          return original.incarnation;
        };
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            incarnation,
            sources.resolver,
            identity,
            java.time.Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    var interrupted =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
            () ->
                successor.installForTransition(
                    null, original.transitionId, original.worldRequest, transfer, deadline()));

    assertThat(accountAbortedAfterInstall).isTrue();
    var durable =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .find(original.source)
            .orElseThrow();
    assertThat(durable.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT state FROM game_session_region_owner_transfer")
                .get(0, String.class))
        .isEqualTo("COMPLETED");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_canonical_binding_transition WHERE"
                        + " transition_id=?",
                    original.transitionId)
                .get(0, String.class))
        .isEqualTo("ABORTED");

    var retainedSql = sqlImage();
    var retainedRedis = physicalImage();
    var recovered = successor.resumeCompletedTransfer(interrupted, deadline());
    assertThat(recovered.status).isEqualTo(durable);
    assertThat(recovered.grant.tokenCorrelation()).isEqualTo(durable.leaseTokenCorrelation());
    assertThat(recovered.evidence).isNull();
    assertThat(sqlImage()).isEqualTo(retainedSql);
    assertThat(physicalImage()).isEqualTo(retainedRedis);
    assertThat(inventory.readRegionTransferTerminalSource(original.transitionId, pinnedCandidate))
        .hasValueSatisfying(terminal -> {
          assertThat(terminal)
              .isInstanceOf(
                  CanonicalGameplayBindingInventoryRepository.AbortedRegionTransferSource.class);
          assertThat(terminal.candidate()).isEqualTo(pinnedCandidate);
        });
    assertThatThrownBy(() -> inventory.readProvisionalCasEvidence(original.transitionId))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not a retryable provisional operation");
    assertThatThrownBy(() -> successor.revalidateBeforeBridge(recovered))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void frozenAbortSelectsRearmedUnresolvedExecutionOverRetainedClosure() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var capacity = capacityOwner();
    capacity.closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(
            capacity
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .disposition())
        .isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
    var teardowns = new CanonicalGameplayAdmittedTeardownRepository(fixture.dsl());
    assertThat(teardowns.readUnresolvedFinal(original.transitionId).closed()).isTrue();

    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var fresh =
        CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(source, CLOCK);
    var proof = fresh.request();
    // Controlled equivalent of Account's exact rearm, changing only the attempt and fences.
    var request =
        new TenantCapacityAdmission.Request(
                proof.identity(),
                proof.admissionAttemptId(),
                controlledCapacity.request().capacityRearmFence() + 1,
                proof.targetNamespace(),
                proof.context(),
                proof.operation(),
                proof.priorShape(),
                proof.requestedShape(),
                proof.evidence(),
                proof.capacityDelta(),
                null)
            .withDigest();
    var prior = controlledCapacity.reservation();
    var result =
        new TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            prior.reservationId(),
            prior.reservationFence() + 1,
            proof.evidence().expiresAt(),
            TenantCapacityAdmission.State.RESERVED,
            proof.evidence().snapshotIdentity(),
            proof.evidence().evaluationIdentity());
    var next =
        new OriginalNewCapacityExecution(
            request,
            result,
            controlledCapacity.transitionId(),
            source.candidateDigest(),
            controlledCapacity.selectedOwnerId(),
            controlledCapacity.selectedOwnerFence());
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            next.selectedOwnerId(), next.selectedOwnerFence());
    capacity.precharge(source, request, owner, deadline());
    assertThat(capacity.authorizeAccountSend(source, request, owner, deadline()))
        .isEqualTo(SendDisposition.AUTHORIZE_NEW);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var bound = raw.bindCapacityExecution(next)) {
      capacity.authorize(source, bound, controlledAccountOpen(), issuerOpen(), next, deadline());
    }
    // Recovery of a lost FINAL follows the rearmed attempt, not the closure before it.
    var unresolved = teardowns.readUnresolvedFinal(original.transitionId);
    assertThat(unresolved.closed()).isFalse();
    assertThat(unresolved.execution().digest()).isEqualTo(next.digest());

    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    UUID transfer =
        repository.within(
            deadline(), ignored -> repository.begin(original.source, original.status));
    assertThat(transfer).isNotNull();
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
    var observed = inventory.readRegionTransferOriginal(original.transitionId, source.candidate());
    assertThat(observed.abortedCandidate()).isEqualTo(source.candidate());
    assertThat(observed.committedSource()).isNull();
    var frozen =
        repository.within(deadline(), ignored -> repository.frozenOriginal(original.transitionId));
    assertThat(frozen)
        .isEqualTo(
            new CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal(
                transfer, next.digest(), source.candidate()));
  }

  @Test
  void retainedAccountAbortStartsNormalHandoffBeforeFirstFreeze() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
    admin.pexpire(ascii(original.grant.key()), 0);

    var successor = actualTransferHandoff();

    assertThat(successor.evidence).isNull();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT state FROM game_session_region_owner_transfer")
                .get(0, String.class))
        .isEqualTo("COMPLETED");
    assertThatThrownBy(() -> inventory.readProvisionalCasEvidence(original.transitionId))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not a retryable provisional operation");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(EmptyHandoffFault.class)
  void committedOriginalStartsHandoffWithoutAnExistingTransfer(EmptyHandoffFault fault)
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var original = regionBinding.installation();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      inventory.commitOriginalNewFinalAdmission(readback);
    }
    var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
    var terminal =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(terminal.disposition()).isEqualTo("COMMITTED");
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
    byte[] session = admin.get(ascii(installation.sessionKey()));

    if (fault == EmptyHandoffFault.PREDECESSOR_COMMITS_TICK) {
      // Redis tick data is already ahead while the predecessor's durable commit is pending.
      var scope = original.source;
      admin.hset(
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  scope.tenantId(), scope.gameInstanceId(), scope.regionId())),
          java.util.Map.of(
              ascii("current_tick_id"), ascii("0"),
              ascii("current_tick_state"), ascii("APPLIED"),
              ascii("current_tick_terminal_at_ms"), ascii(Long.toString(CLOCK.millis()))));
    }
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor =
        fault == EmptyHandoffFault.NONE
            ? actualTransferHandoff()
            : exerciseEmptyTransfer(original, fault);

    if (fault == EmptyHandoffFault.NONE || fault == EmptyHandoffFault.PREDECESSOR_COMMITS_TICK) {
      assertThat(fixture.dsl().fetchCount(DSL.table("game_session_region_owner_transfer")))
          .isZero();
    }
    assertThat(successor.evidence).isNull();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(session);
    var current = inventory.readRegionTransferOriginalSource(fixture.transitionId(), retained);
    assertThat(current.finalReceipt()).isEqualTo(retained.finalReceipt());
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(terminal.canonicalReadback());
  }

  private enum EmptyHandoffFault {
    NONE,
    PREDECESSOR_COMMITS_TICK,
    BEFORE_INSTALL_COMMIT,
    AFTER_INSTALL_COMMIT
  }

  private CanonicalGameplayRegionLeaseOwner.Installation exerciseEmptyTransfer(
      CanonicalGameplayRegionLeaseOwner.Installation original, EmptyHandoffFault fault)
      throws Exception {
    var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    var failedOnce = new java.util.concurrent.atomic.AtomicBoolean();
    var advancedTick = new AtomicBoolean();
    CanonicalGameplayRegionIncarnationSource incarnation =
        scope -> {
          var current = statusRepository.find(original.source).orElseThrow();
          if (fault == EmptyHandoffFault.PREDECESSOR_COMMITS_TICK
              && current.executorFence().equals(original.status.executorFence())
              && admin.get(ascii(original.grant.key())) != null
              && advancedTick.compareAndSet(false, true)) {
            var source = original.source;
            assertThat(
                    fixture
                        .dsl()
                        .execute(
                            "UPDATE game_session_region_runtime_status SET last_committed_tick_id ="
                                + " 0, last_committed_tick_batch_id = 'batch-0' WHERE tenant_id = ?"
                                + " AND game_instance_id = ? AND region_id = ?",
                            source.tenantId(),
                            source.gameInstanceId(),
                            source.regionId()))
                .isEqualTo(1);
          }
          if (fault == EmptyHandoffFault.AFTER_INSTALL_COMMIT
              && current.executorFence().compareTo(original.status.executorFence()) > 0
              && failedOnce.compareAndSet(false, true)) {
            throw new IllegalStateException("Controlled post-install verification unavailable");
          }
          return original.incarnation;
        };
    var installerSql =
        org.jooq.impl.DSL.using(
            fixture
                .dsl()
                .configuration()
                .derive(
                    new DefaultExecuteListener() {
                      @Override
                      public void executeStart(org.jooq.ExecuteContext context) {
                        String sql = context.sql();
                        if (fault == EmptyHandoffFault.BEFORE_INSTALL_COMMIT
                            && sql != null
                            && sql.startsWith(
                                "UPDATE game_session_region_runtime_status SET executor_fence")
                            && failedOnce.compareAndSet(false, true)) {
                          throw new IllegalStateException(
                              "Controlled refusal before empty owner installation");
                        }
                      }
                    }));
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(installerSql, CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            installerSql, CLOCK, repository, capacityOwner(), receiver);
    var resolver = org.mockito.Mockito.spy(sources.resolver);
    var resumeWorldReads = new java.util.concurrent.atomic.AtomicInteger();
    var refuseFinalWorldRead = new AtomicBoolean();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              if (refuseFinalWorldRead.get() && resumeWorldReads.incrementAndGet() == 3) {
                throw new IllegalStateException("Controlled final World source unavailable");
              }
              return invocation.callRealMethod();
            })
        .when(resolver)
        .resolve(
            org.mockito.ArgumentMatchers.eq(original.worldRequest),
            org.mockito.ArgumentMatchers.any(io.grpc.Deadline.class));
    var owner =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            installerSql,
            ownerClient,
            ownerUri,
            catalog,
            incarnation,
            resolver,
            new net.firedevops.firemud.common.runtime.RuntimeIdentity(
                "game-session-service",
                "empty-transfer-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-test-image"),
            Duration.ofSeconds(30),
            CLOCK);
    if (fault == EmptyHandoffFault.PREDECESSOR_COMMITS_TICK) {
      var installed =
          owner.installForTransition(
              null, original.transitionId, original.worldRequest, transfer, deadline());
      assertThat(advancedTick).isTrue();
      assertThat(installed.status.lastCommittedTickId()).isZero();
      assertThat(installed.status.lastCommittedTickBatchId()).isEqualTo("batch-0");
      return installed;
    }
    var interrupted =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
            () ->
                owner.installForTransition(
                    null, original.transitionId, original.worldRequest, transfer, deadline()));
    assertThat(failedOnce).isTrue();
    var installed = statusRepository.find(original.source).orElseThrow();
    long fenceSequence = regionFenceSequence();
    if (fault == EmptyHandoffFault.BEFORE_INSTALL_COMMIT) {
      assertThat(installed).isEqualTo(original.status);
      String retainedSql = sqlImage();
      resumeWorldReads.set(0);
      refuseFinalWorldRead.set(true);
      try {
        assertThatThrownBy(() -> owner.resumeCompletedTransfer(interrupted, deadline()))
            .isInstanceOf(CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class)
            .hasRootCauseMessage("Controlled final World source unavailable");
      } finally {
        refuseFinalWorldRead.set(false);
      }
      assertThat(resumeWorldReads.get()).isEqualTo(3);
      assertThat(statusRepository.find(original.source)).contains(installed);
      assertThat(sqlImage()).isEqualTo(retainedSql);
      // nextval is not transactional: the commit-guard failure rolls back rows but consumes a
      // fence.
      assertThat(regionFenceSequence()).isEqualTo(fenceSequence + 1);
      fenceSequence++;
    }
    byte[] successorLeaseKey = ascii(original.grant.key());
    byte[] retainedGrant = null;
    long retainedExpiry = 0L;
    if (fault == EmptyHandoffFault.AFTER_INSTALL_COMMIT) {
      retainedGrant = admin.get(successorLeaseKey);
      retainedExpiry = admin.pexpiretime(successorLeaseKey);
      assertThat(retainedGrant).isNotEmpty();
      assertThat(retainedExpiry).isGreaterThan(CLOCK.millis());
    }
    var successor = owner.resumeCompletedTransfer(interrupted, deadline());
    if (fault == EmptyHandoffFault.AFTER_INSTALL_COMMIT) {
      assertThat(admin.get(successorLeaseKey)).containsExactly(retainedGrant);
      assertThat(admin.pexpiretime(successorLeaseKey)).isEqualTo(retainedExpiry);
    }
    if (fault == EmptyHandoffFault.BEFORE_INSTALL_COMMIT) {
      assertThat(successor.status.executorFence()).isGreaterThan(installed.executorFence());
      assertThat(regionFenceSequence()).isEqualTo(fenceSequence + 1);
    } else {
      assertThat(successor.status).isEqualTo(installed);
      assertThat(regionFenceSequence()).isEqualTo(fenceSequence);
    }
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
    return successor;
  }

  private long regionFenceSequence() {
    return fixture
        .dsl()
        .fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
        .get(0, Long.class);
  }

  @Test
  void committedOriginalCanStartTopologyHandoffUnderRetainedAccountFenceIntent() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var original = regionBinding.installation();
    var accountOpen = controlledAccountOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen(), controlledCapacity, deadline())) {
      inventory.commitOriginalNewFinalAdmission(readback);
    }

    var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
    assertThat(retained.transitionStatus())
        .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    var terminal =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    byte[] session = admin.get(ascii(installation.sessionKey()));
    byte[] accountBarrier =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
            admin, ascii(accountOpen.key()));
    String originalRepair =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT to_jsonb(repair)::text FROM"
                    + " game_session_canonical_account_member_repair_operation repair WHERE"
                    + " transition_id=?",
                fixture.transitionId())
            .get(0, String.class);

    var fenceIntent =
        new CanonicalGameplayAccountAdmissionBarrierRepository(fixture.dsl())
            .beginFenceIntent(source.candidate().bindingIdentity().accountId(), UUID.randomUUID());
    assertThat(fenceIntent.state().name()).isEqualTo("ACQUISITION_INTENT");
    assertThat(fenceIntent.cohortRows())
        .filteredOn(row ->
            row.kind() == CanonicalGameplayAccountAdmissionFenceIntent.CohortKind.TRANSITION
                && row.sourceKey().equals(fixture.transitionId().toString()))
        .hasSize(1);
    String fencedControl =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT to_jsonb(control)::text FROM"
                    + " game_session_canonical_account_coverage_control control WHERE account_id=?",
                source.candidate().bindingIdentity().accountId())
            .get(0, String.class);

    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    var underFence = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
    assertThat(underFence.finalReceipt()).isEqualTo(retained.finalReceipt());

    admin.pexpire(ascii(original.grant.key()), 0);
    var successor = actualTransferHandoff();

    assertThat(successor.evidence).isNull();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(session);
    assertThat(
            CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
                admin, ascii(accountOpen.key())))
        .containsExactly(accountBarrier);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT to_jsonb(control)::text FROM"
                        + " game_session_canonical_account_coverage_control control WHERE"
                        + " account_id=?",
                    source.candidate().bindingIdentity().accountId())
                .get(0, String.class))
        .isEqualTo(fencedControl);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT to_jsonb(repair)::text FROM"
                        + " game_session_canonical_account_member_repair_operation repair WHERE"
                        + " transition_id=?",
                    fixture.transitionId())
                .get(0, String.class))
        .isEqualTo(originalRepair);
    assertThat(
            inventory
                .readRegionTransferOriginalSource(fixture.transitionId(), underFence)
                .finalReceipt())
        .isEqualTo(retained.finalReceipt());
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(terminal.canonicalReadback());

    // A mismatched retained revision cannot authenticate the current acquisition intent.
    assertThat(
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_canonical_account_coverage_control"
                        + " SET inventory_snapshot_revision = inventory_snapshot_revision + 1"
                        + " WHERE account_id = ? AND state = 'ACQUISITION_INTENT'",
                    source.candidate().bindingIdentity().accountId()))
        .isOne();
    assertThatThrownBy(
            () -> inventory.readRegionTransferOriginalSource(fixture.transitionId(), retained))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("Current Account acquisition intent is not its exact retained fence owner");
  }

  @Test
  void frozenProvisionalOriginalResumesUnderExactAccountAcquisitionIntent() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var candidate = inventory.readOriginalNewFinalAdmissionSource(decision).candidate();
    var refuseFirstInstall = new AtomicBoolean(true);
    var installationSql =
        DSL.using(
            fixture
                .dsl()
                .configuration()
                .deriveAppending(
                    new DefaultExecuteListener() {
                      @Override
                      public void executeStart(ExecuteContext context) {
                        String statement = context.sql();
                        if (statement != null
                            && statement.startsWith(
                                "UPDATE game_session_region_runtime_status SET executor_fence")
                            && refuseFirstInstall.compareAndSet(true, false)) {
                          throw new IllegalStateException("Controlled first installation refusal");
                        }
                      }
                    }));
    var repository =
        new CanonicalGameplayRegionOwnerTransferRepository(installationSql, CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            installationSql, CLOCK, repository, capacityOwner(), receiver);
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            installationSql,
            ownerClient,
            ownerUri,
            catalog,
            scope -> original.incarnation,
            sources.resolver,
            new net.firedevops.firemud.common.runtime.RuntimeIdentity(
                "game-session-service",
                "frozen-provisional-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-test-image"),
            Duration.ofSeconds(30),
            CLOCK);
    byte[] leaseKey = ascii(original.grant.key());
    assertThat(admin.pexpire(leaseKey, 0)).isTrue();
    var interrupted =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
            () ->
                successor.installForTransition(
                    null, original.transitionId, original.worldRequest, transfer, deadline()));
    assertThat(refuseFirstInstall).isFalse();
    var frozen = transfer.frozenOriginal(original.transitionId, deadline());
    assertThat(frozen).isNotNull();
    assertThat(frozen.candidate()).isEqualTo(candidate);
    byte[] retainedGrant = admin.get(leaseKey);
    assertThat(retainedGrant).isNotEmpty();

    var intent =
        new CanonicalGameplayAccountAdmissionBarrierRepository(fixture.dsl())
            .beginFenceIntent(candidate.bindingIdentity().accountId(), UUID.randomUUID());
    assertThat(intent.state().name()).isEqualTo("ACQUISITION_INTENT");
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);

    var resumed = successor.resumeCompletedTransfer(interrupted, deadline());
    assertThat(resumed.evidence).isNull();
    assertThat(resumed.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(admin.get(leaseKey)).containsExactly(retainedGrant);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id = ?",
                    frozen.transferId())
                .get(0, String.class))
        .isEqualTo("COMPLETED");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_canonical_binding_transition WHERE"
                        + " transition_id = ?",
                    original.transitionId)
                .get(0, String.class))
        .isEqualTo("PROVISIONAL");
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
  }

  @Test
  void resumesFrozenPredecessorBeforeEnrollmentWithoutOpeningAccountAdmission() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var candidate = inventory.readOriginalNewFinalAdmissionSource(decision).candidate();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            repository,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture()
                .receiver(repository, tags));
    var transferId =
        repository.within(
            deadline(), ignored -> repository.begin(original.source, original.status));
    assertThat(transferId).isNotNull();
    assertThat(transfer.frozenOriginal(original.transitionId, deadline())).isNull();

    var intent =
        new CanonicalGameplayAccountAdmissionBarrierRepository(fixture.dsl())
            .beginFenceIntent(candidate.bindingIdentity().accountId(), UUID.randomUUID());
    assertThat(intent.state().name()).isEqualTo("ACQUISITION_INTENT");

    var topology =
        inventory.readRegionTransferOriginal(original.transitionId, null).topologyCandidate();
    assertThat(topology.preEnrollmentTransferId()).isEqualTo(transferId);
    assertThat(topology.candidate()).isEqualTo(candidate);
    assertThat(topology.frozenProvisional()).isNull();
    assertThat(transfer.frozenOriginal(original.transitionId, deadline())).isNull();
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);

    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> original.incarnation,
            sources.resolver,
            new net.firedevops.firemud.common.runtime.RuntimeIdentity(
                "game-session-service",
                "pre-enrollment-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-test-image"),
            Duration.ofSeconds(30),
            CLOCK);
    assertThat(admin.pexpire(ascii(original.grant.key()), 0)).isTrue();
    var resumed =
        successor.installForTransition(
            null, original.transitionId, original.worldRequest, transfer, deadline());
    assertThat(resumed.evidence).isNull();
    assertThat(resumed.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT t.state, i.fence_readback IS NOT NULL AS has_fence FROM"
                        + " game_session_region_owner_transfer t JOIN"
                        + " game_session_region_owner_transfer_item i ON"
                        + " i.transfer_id=t.transfer_id JOIN"
                        + " game_session_original_new_capacity_execution e ON"
                        + " e.execution_digest=i.execution_digest WHERE t.transfer_id=? AND"
                        + " e.transition_id=?",
                    transferId,
                    original.transitionId)
                .intoArray())
        .containsExactly("COMPLETED", true);
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void frozenTransferResumesExactTerminalOriginalThatCommittedBeforeCapture(
      boolean attemptCommitBehindCensusLock) throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    UUID transferId;
    String finalSessionSha256;
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      transferId =
          repository.within(
              deadline(), ignored -> repository.begin(original.source, original.status));
      assertThat(transferId).isNotNull();
      finalSessionSha256 = readback.finalSessionSha256();
      if (attemptCommitBehindCensusLock) {
        var inserted = new AtomicBoolean();
        var beforeInsert =
            new DefaultExecuteListener() {
              @Override
              public void executeStart(ExecuteContext context) {
                String sql = context.sql();
                if (sql != null
                    && sql.startsWith("INSERT INTO game_session_region_owner_transfer_item ")
                    && inserted.compareAndSet(false, true)) {
                  // Capture already holds the inventory revision lock while inserting items.
                  fixture
                      .dsl()
                      .transaction(configuration -> {
                        var finalSql = DSL.using(configuration);
                        // Bound the independent transaction while capture holds the lock.
                        finalSql.execute("SET LOCAL lock_timeout = '1s'");
                        new CanonicalGameplayBindingInventoryRepository(finalSql)
                            .commitOriginalNewFinalAdmission(readback);
                      });
                }
              }
            };
        var captureSql = DSL.using(fixture.dsl().configuration().deriveAppending(beforeInsert));
        var captureRepository =
            new CanonicalGameplayRegionOwnerTransferRepository(captureSql, CLOCK, tags);
        assertThatThrownBy(() ->
                captureRepository.within(
                    deadline(), ignored -> captureRepository.capture(transferId)))
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> {
                  assertThat(failure.sqlState()).isEqualTo("55P03");
                  assertThat(failure).hasMessageContaining("lock timeout");
                });
        assertThat(inserted).isTrue();
        assertThat(
                fixture
                    .dsl()
                    .fetchSingle(
                        "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                        transferId)
                    .get(0, String.class))
            .isEqualTo("FROZEN");
        assertThat(
                fixture
                    .dsl()
                    .fetchSingle(
                        "SELECT count(*) FROM game_session_region_owner_transfer_item WHERE"
                            + " transfer_id=?",
                        transferId)
                    .get(0, long.class))
            .isZero();
      }
      inventory.commitOriginalNewFinalAdmission(readback);
    }
    var captured = repository.within(deadline(), ignored -> repository.capture(transferId));
    assertThat(captured).isEmpty();
    var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
    byte[] committed = admin.get(ascii(installation.sessionKey()));
    assertThat(retained.finalReceipt())
        .hasValueSatisfying(
            receipt -> assertThat(receipt.finalSessionSha256()).isEqualTo(finalSessionSha256));
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            original,
            sources.resolver,
            transfer,
            deadline());
    assertThat(successor.evidence).isNull();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    var completed = fixture.dsl().fetchSingle("SELECT * FROM game_session_region_owner_transfer");
    assertThat(completed.get("transfer_id", UUID.class)).isEqualTo(transferId);
    assertThat(completed.get("state", String.class)).isEqualTo("COMPLETED");
    assertThat(fixture.dsl().fetchCount(DSL.table("game_session_region_owner_transfer_item")))
        .isZero();
    assertThat(
            inventory
                .readRegionTransferOriginalSource(fixture.transitionId(), retained)
                .finalReceipt())
        .isEqualTo(retained.finalReceipt());
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(committed);
  }

  @Test
  void secondFrozenHandoffResumesOlderOriginalAbortedBeforeCapture() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var originalCandidate = inventory.readOriginalNewFinalAdmissionSource(decision).candidate();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);

    UUID firstTransferId =
        transfer.advanceWithSuccessorGrant(
            original.source, original.status, deadline(), null, budget -> budget.check());
    assertThat(firstTransferId).isNotNull();
    admin.pexpire(ascii(original.grant.key()), 0);
    var firstSuccessor =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            original,
            sources.resolver,
            transfer,
            deadline());
    assertThat(firstSuccessor.status.executorFence())
        .isGreaterThan(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT state FROM game_session_region_owner_transfer WHERE transfer_id=?",
                    firstTransferId)
                .get(0, String.class))
        .isEqualTo("COMPLETED");
    String retainedFenceSql =
        "SELECT fence_dispatch_id,fence_readback,incarnation_digest"
            + " FROM game_session_region_owner_transfer_item"
            + " WHERE transfer_id=? AND execution_digest=?";
    var firstFence =
        fixture.dsl().fetchSingle(retainedFenceSql, firstTransferId, controlledCapacity.digest());
    assertThat(firstFence.get("fence_dispatch_id", UUID.class)).isNotNull();
    assertThat(firstFence.get("fence_readback", byte[].class)).isNotEmpty();

    UUID secondTransferId =
        repository.within(
            deadline(), ignored -> repository.begin(firstSuccessor.source, firstSuccessor.status));
    // Leave the committed second freeze without capture, as after an interrupted process.
    assertThat(secondTransferId).isNotNull().isNotEqualTo(firstTransferId);
    var secondFrozen =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT old_owner_id,old_owner_fence,state FROM game_session_region_owner_transfer"
                    + " WHERE transfer_id=?",
                secondTransferId);
    assertThat(secondFrozen.get("old_owner_id", String.class))
        .isEqualTo(firstSuccessor.status.ownerInstanceId())
        .isNotEqualTo(controlledCapacity.selectedOwnerId());
    assertThat(secondFrozen.get("old_owner_fence", Long.class))
        .isGreaterThan(controlledCapacity.selectedOwnerFence());
    assertThat(secondFrozen.get("state", String.class)).isEqualTo("FROZEN");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT count(*) FROM game_session_region_owner_transfer_item WHERE"
                        + " transfer_id=?",
                    secondTransferId)
                .get(0, Long.class))
        .isZero();
    assertThat(fixture.recordOriginalAccountAbort().isAccountAborted()).isTrue();

    var frozenOriginal =
        repository.within(deadline(), ignored -> repository.frozenOriginal(fixture.transitionId()));
    assertThat(frozenOriginal).isNotNull();
    assertThat(frozenOriginal.transferId()).isEqualTo(secondTransferId);
    assertThat(frozenOriginal.executionDigest()).isEqualTo(controlledCapacity.digest());
    assertThat(frozenOriginal.candidate().canonicalBytes())
        .containsExactly(originalCandidate.canonicalBytes());

    byte[] candidateBytes = admin.get(ascii(installation.sessionKey()));
    var changedStorage =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags, "replacement-storage");
    var changedTransfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), changedStorage);
    assertThatThrownBy(() ->
            changedTransfer.resumeWithSuccessorGrant(
                frozenOriginal,
                firstSuccessor.source,
                firstSuccessor.status,
                deadline(),
                null,
                budget -> budget.check()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Normal region owner transfer is held")
        .hasStackTraceContaining("CanonicalGameplayRegionOwnerTransferRepository.fenceDispatch");
    var heldFence =
        fixture.dsl().fetchSingle(retainedFenceSql, secondTransferId, controlledCapacity.digest());
    assertThat(heldFence.get("fence_dispatch_id", UUID.class)).isNull();
    assertThat(heldFence.get("fence_readback", byte[].class)).isNull();
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidateBytes);

    var thirdIdentity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "third-owner-handoff",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "controlled-test-image");
    CanonicalGameplayRegionIncarnationSource thirdIncarnation =
        scope -> {
          assertThat(scope).isEqualTo(firstSuccessor.incarnation.scope());
          return firstSuccessor.incarnation;
        };
    var thirdOwner =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            thirdIncarnation,
            sources.resolver,
            thirdIdentity,
            Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(firstSuccessor.grant.key()), 0);
    var secondSuccessor =
        thirdOwner.installForTransition(
            null, firstSuccessor.transitionId, firstSuccessor.worldRequest, transfer, deadline());
    var secondFence =
        fixture.dsl().fetchSingle(retainedFenceSql, secondTransferId, controlledCapacity.digest());
    assertThat(secondFence.get("fence_dispatch_id", UUID.class)).isNull();
    assertThat(secondFence.get("fence_readback", byte[].class))
        .containsExactly(firstFence.get("fence_readback", byte[].class));
    assertThat(secondFence.get("incarnation_digest", String.class))
        .isEqualTo(firstFence.get("incarnation_digest", String.class));
    assertThat(
            fixture
                .dsl()
                .fetchSingle(retainedFenceSql, firstTransferId, controlledCapacity.digest()))
        .isEqualTo(firstFence);
    assertThat(secondSuccessor.status.ownerInstanceId()).isEqualTo("third-owner-handoff");
    assertThat(secondSuccessor.status.executorFence())
        .isGreaterThan(firstSuccessor.status.executorFence());
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidateBytes);
    var retainedExecution =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT selected_owner_id,selected_owner_fence,status FROM"
                    + " game_session_original_new_capacity_execution WHERE execution_digest=?",
                controlledCapacity.digest());
    assertThat(retainedExecution.get("selected_owner_id", String.class))
        .isEqualTo(controlledCapacity.selectedOwnerId());
    assertThat(retainedExecution.get("selected_owner_fence", Long.class))
        .isEqualTo(controlledCapacity.selectedOwnerFence());
    assertThat(retainedExecution.get("status", String.class)).isEqualTo("AUTHORIZED");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT old_owner_id,old_owner_fence,new_owner_id,new_owner_fence,state FROM"
                        + " game_session_region_owner_transfer WHERE transfer_id=?",
                    secondTransferId)
                .get("state", String.class))
        .isEqualTo("COMPLETED");
    var completedSecondTransfer =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT old_owner_id,old_owner_fence,new_owner_id,new_owner_fence FROM"
                    + " game_session_region_owner_transfer WHERE transfer_id=?",
                secondTransferId);
    assertThat(completedSecondTransfer.get("old_owner_id", String.class))
        .isEqualTo(firstSuccessor.status.ownerInstanceId());
    assertThat(completedSecondTransfer.get("new_owner_id", String.class))
        .isEqualTo("third-owner-handoff");
    assertThat(completedSecondTransfer.get("new_owner_fence", Long.class))
        .isGreaterThan(completedSecondTransfer.get("old_owner_fence", Long.class));
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_canonical_binding_transition WHERE"
                        + " transition_id=?",
                    fixture.transitionId())
                .get(0, String.class))
        .isEqualTo("ABORTED");
  }

  @Test
  void frozenTransferResumesSameCommittedOriginalAfterFenceRetentionFailure() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    byte[] committed;
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var ignored =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      committed = admin.get(ascii(installation.sessionKey()));
    }
    var original = regionBinding.installation();
    var failRetention = new java.util.concurrent.atomic.AtomicBoolean(true);
    var failed = new java.util.concurrent.atomic.AtomicBoolean();
    var observer =
        new org.jooq.impl.DefaultExecuteListener() {
          @Override
          public void executeStart(org.jooq.ExecuteContext context) {
            String query = context.sql();
            if (query == null || !query.contains(" SET fence_readback=")) return;
            if (!failRetention.get()) return;
            assertThat(
                    fixture
                        .dsl()
                        .fetchSingle(
                            "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                                + " execution_digest=?",
                            controlledCapacity.digest())
                        .get(0, String.class))
                .isEqualTo("COMMITTED");
            assertThat(
                    fixture
                        .dsl()
                        .fetchSingle(
                            "SELECT original_new_final_session_sha256 FROM"
                                + " game_session_canonical_binding_transition WHERE"
                                + " transition_id=?",
                            fixture.transitionId())
                        .get(0, String.class))
                .isNotBlank();
            failed.set(true);
            throw new IllegalStateException("Controlled failure after positive SQL retention");
          }
        };
    var observedSql =
        org.jooq.impl.DSL.using(fixture.dsl().configuration().deriveAppending(observer));
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(observedSql, CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            observedSql, CLOCK, repository, capacityOwner(), receiver);
    var identity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "final-owner-handoff",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "controlled-test-image");
    CanonicalGameplayRegionIncarnationSource incarnation =
        scope -> {
          assertThat(scope).isEqualTo(original.incarnation.scope());
          return original.incarnation;
        };
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            incarnation,
            sources.resolver,
            identity,
            Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    var frozenFailure =
        org.junit.jupiter.api.Assertions.assertThrows(
            CanonicalGameplayRegionLeaseOwner.FrozenTransferUnconfirmed.class,
            () ->
                successor.installForTransition(
                    null, original.transitionId, original.worldRequest, transfer, deadline()));
    assertThat(failed).isTrue();
    var frozen = fixture.dsl().fetchSingle("SELECT * FROM game_session_region_owner_transfer");
    UUID transferId = frozen.get("transfer_id", UUID.class);
    String intent = frozen.get("intent_digest", String.class);
    assertThat(frozen.get("state", String.class)).isEqualTo("FROZEN");
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
    var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
    assertThat(retained.transitionStatus())
        .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    assertThat(retained.finalReceipt()).isPresent();
    String executionImage =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT to_jsonb(e)::text FROM game_session_original_new_capacity_execution e WHERE"
                    + " execution_digest=?",
                controlledCapacity.digest())
            .get(0, String.class);
    long sequence = regionFenceSequence();
    byte[] frozenGrant = admin.get(ascii(original.grant.key()));
    assertThat(frozenGrant).isNotEmpty();
    String frozenGrantCorrelation =
        CanonicalGameplayIssuerMemberV2Codec.sha256(frozenGrant).substring("sha256:".length());
    assertThat(frozenGrantCorrelation).isNotEqualTo(original.grant.tokenCorrelation());
    failRetention.set(false);
    var recovered = successor.resumeFrozenTransfer(frozenFailure, deadline());
    assertThat(recovered.grant.tokenCorrelation()).isEqualTo(frozenGrantCorrelation);
    assertThat(admin.get(ascii(recovered.grant.key()))).containsExactly(frozenGrant);
    assertThat(recovered.status.ownerInstanceId()).isEqualTo("final-owner-handoff");
    var completed = fixture.dsl().fetchSingle("SELECT * FROM game_session_region_owner_transfer");
    assertThat(completed.get("transfer_id", UUID.class)).isEqualTo(transferId);
    assertThat(completed.get("intent_digest", String.class)).isEqualTo(intent);
    assertThat(completed.get("state", String.class)).isEqualTo("COMPLETED");
    assertThat(regionFenceSequence()).isEqualTo(sequence + 1);
    assertThat(
            inventory
                .readRegionTransferOriginalSource(fixture.transitionId(), retained)
                .finalReceipt())
        .isEqualTo(retained.finalReceipt());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT to_jsonb(e)::text FROM game_session_original_new_capacity_execution e"
                        + " WHERE execution_digest=?",
                    controlledCapacity.digest())
                .get(0, String.class))
        .isEqualTo(executionImage);
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(committed);
    assertThat(recovered.evidence)
        .as("committed continuation grants no provisional bridge authority")
        .isNull();
    var leases = new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog);
    byte[] successorLease = admin.get(ascii(recovered.grant.key()));
    assertThat(successorLease).isNotNull();
    long successorLeaseExpiry = admin.pexpiretime(ascii(recovered.grant.key()));
    assertThat(successorLeaseExpiry).isGreaterThan(CLOCK.millis());
    // Present the actual predecessor grant to the same renewal path used by an incumbent.
    assertThatThrownBy(() -> leases.renew(original.grant, Duration.ofSeconds(30)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Canonical Game Session region lease is unavailable");
    assertThat(admin.get(ascii(recovered.grant.key()))).containsExactly(successorLease);
    assertThat(admin.pexpiretime(ascii(recovered.grant.key()))).isEqualTo(successorLeaseExpiry);
    leases.requireCurrent(recovered.grant);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(recovered.status);
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
                .get(0, Long.class))
        .isEqualTo(sequence + 1);
  }

  private net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus
      resumeAbortedOriginalWithLeaseOwner(
          CanonicalGameplayRegionOwnerTransferCoordinator transfer,
          CanonicalGameplayRegionLeaseOwner.Installation original,
          Clock transferClock) {
    var resumed =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            original,
            sources.resolver,
            transfer,
            transferClock.millis() + 5000L,
            transferClock);
    assertThat(resumed.evidence).isNull();
    return resumed.status;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void abortedCapturedOriginalRetainsPhysicalClosureBeforeSuccessorInstallation(
      boolean closeBeforeAbort) throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    UUID id =
        repository.within(
            deadline(), ignored -> repository.begin(original.source, original.status));
    var captured = repository.within(deadline(), ignored -> repository.capture(id));
    assertThat(captured).hasSize(1);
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
    byte[] tombstone =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(
            admin,
            ascii(
                capacityKey(tags.assignmentForRetainedCapacityExecution(fixture.transitionId()))));
    assertThat(
            transfer.advanceWithSuccessorGrant(
                original.source, original.status, deadline(), null, budget -> budget.check()))
        .isEqualTo(id);
    admin.pexpire(ascii(original.grant.key()), 0);
    var installed = installAbortedTransferSuccessor(transfer, original, id, CLOCK);
    assertThat(installed.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            receiver
                .observeForRegionOwnerTransfer(id, 0, deadline())
                .regionOwnerTransferContext()
                .controlState())
        .isEqualTo("COMPLETED");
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

  private net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus
      installAbortedTransferSuccessor(
          CanonicalGameplayRegionOwnerTransferCoordinator transfer,
          CanonicalGameplayRegionLeaseOwner.Installation original,
          UUID transferId,
          Clock transferClock) {
    var identity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "aborted-original-successor",
            "localhost",
            transferClock.instant(),
            "test",
            "test",
            "controlled-test-image");
    var leases = new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog);
    var grant =
        leases.acquire(
            original.source, original.status.regionEpoch(), Duration.ofSeconds(30), identity);
    leases.requireGrantScope(grant, original.source, original.status.regionEpoch(), identity);
    var preparation =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .findTimelinePreparation(original.source)
            .orElseThrow();
    leases.verifyInitializedTimeline(grant, preparation);
    leases.requireCurrent(grant);
    var installed =
        transfer.install(
            transferId,
            original.source,
            original.status,
            grant.tokenCorrelation(),
            identity.service(),
            identity.serviceInstanceId(),
            transferClock.millis() + 5000L,
            null,
            preparation,
            null,
            budget -> () -> {},
            budget -> leases.forInstallation(transferClock, budget).requireCurrent(grant));
    leases.requireCurrent(grant);
    return installed.status();
  }
}
