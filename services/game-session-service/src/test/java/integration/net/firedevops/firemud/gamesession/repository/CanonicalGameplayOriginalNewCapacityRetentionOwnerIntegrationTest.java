package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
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
class CanonicalGameplayOriginalNewCapacityRetentionOwnerIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @Test
  void transferFenceRejectsChangedCandidateDigestBeforeSubmittingRedis() throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    var changed =
        new net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution(
            controlledCapacity.request(),
            controlledCapacity.reservation(),
            controlledCapacity.transitionId(),
            "sha256:" + "0".repeat(64),
            controlledCapacity.selectedOwnerId(),
            controlledCapacity.selectedOwnerFence());
    assertThat(changed.transitionId()).isEqualTo(source.candidate().bindingDecisionId());
    assertThat(changed.request().identity().tenantId())
        .isEqualTo(source.candidate().bindingIdentity().tenantId());
    assertThat(changed.candidateDigest())
        .isNotEqualTo(
            CanonicalGameplayIssuerMemberV2Codec.sha256(source.candidate().canonicalBytes()));
    String retained = sqlImage();
    Map<String, String> physical = physicalImage();

    var noRedis = mock(RedisClient.class);
    var redisOwner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(noRedis, catalog, CLOCK, tags);
    var preparedDispatch = mock(CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch.class);
    var sealedDispatch = mock(CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch.class);
    when(sealedDispatch.sealed()).thenReturn(true);

    String bindingCheck =
        CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.class.getName()
            + ".requireExecutionBinding(";
    assertThatThrownBy(() ->
            redisOwner.prepareTransferReceipt(
                changed, source.candidate(), assignment, preparedDispatch, deadline()))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(bindingCheck);
    assertThatThrownBy(() ->
            redisOwner.applyTransferReceipt(
                changed, source.candidate(), assignment, sealedDispatch, deadline()))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(bindingCheck);
    verifyNoInteractions(noRedis);
    assertThat(admin.type(ascii(capacityKey(assignment)))).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void failedPositiveRetentionRollsBackFinalReceiptAndExactRecoveryCommitsBoth() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    String before = sqlImage();
    var retentionAttempted = new java.util.concurrent.atomic.AtomicBoolean();
    var observer =
        new org.jooq.impl.DefaultExecuteListener() {
          @Override
          public void executeStart(org.jooq.ExecuteContext context) {
            String query = context.sql();
            if (query == null
                || !query.startsWith("UPDATE game_session_original_new_capacity_execution")
                || !query.contains("terminal_readback")) return;
            retentionAttempted.set(true);
            assertThat(sqlImage()).isEqualTo(before);
            throw new IllegalStateException("Controlled positive execution retention failure");
          }
        };
    var observedSql =
        org.jooq.impl.DSL.using(fixture.dsl().configuration().deriveAppending(observer));
    var observedInventory = new CanonicalGameplayBindingInventoryRepository(observedSql);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      var committedRedis = physicalImage();
      assertThatThrownBy(
              () -> observedInventory.commitOriginalNewFinalAdmission(readback, CLOCK, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Controlled positive execution retention failure");
      assertThat(retentionAttempted).isTrue();
      assertThat(sqlImage()).isEqualTo(before);
      assertThatThrownBy(() ->
              capacityOwner()
                  .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
          .isInstanceOf(IllegalStateException.class);
      // A replacement configured for a new namespace must recover the original, already applied
      // effect using the namespace bound to the exact stored request.
      var replacementTags =
          new CanonicalGameplayTenantGameplayTagRepository(fixture.dsl(), "replacement", 1);
      var replacementOwner =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              fixture.dsl(), ownerClient, catalog, CLOCK, replacementTags);
      var recovered =
          replacementOwner.retainCommittedBeforeCleanup(
              controlledCapacity.request(), controlledCapacity.reservation(), deadline());
      assertThat(recovered.disposition()).isEqualTo("COMMITTED");
      assertThat(recovered.physicalDigest()).isEqualTo("sha256:" + readback.finalSessionSha256());
      assertThat(
              inventory
                  .readOriginalNewFinalAdmissionSource(decision)
                  .finalReceipt()
                  .orElseThrow()
                  .finalSessionSha256())
          .isEqualTo(readback.finalSessionSha256());
      assertThat(
              capacityOwner()
                  .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                  .canonicalReadback())
          .containsExactly(recovered.canonicalReadback());
      assertThat(physicalImage()).isEqualTo(committedRedis);
    }
  }

  @Test
  void historicalFinalReceiptWithoutCapacityEvidenceCannotMintCurrentSource() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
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

    fixture
        .dsl()
        .transaction(configuration -> {
          var historical = org.jooq.impl.DSL.using(configuration);
          // Reproduce the retained pre-V1063 receipt shape without granting a normal writer
          // this mutation.
          historical.execute("SET LOCAL session_replication_role = replica");
          assertThat(
                  historical.execute(
                      "UPDATE game_session_canonical_binding_transition SET"
                          + " original_new_capacity_execution_digest = NULL WHERE transition_id"
                          + " = ?",
                      fixture.transitionId()))
              .isEqualTo(1);
        });

    String retained = sqlImage();
    var physical = physicalImage();
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .hasMessageContaining(
            "Historical original NEW receipt lacks exact capacity execution evidence");
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void previouslySplitReceiptRequiresExactPhysicalProofAndRetainsIdempotently() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      commitHistoricalSplitReceipt(readback);
    }
    var request = controlledCapacity.request();
    var reservation = controlledCapacity.reservation();
    var owner = capacityOwner();
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_original_new_capacity_execution SET status = 'CLOSED',"
                        + " terminal_readback = ? WHERE execution_digest = ?",
                    new byte[] {1},
                    controlledCapacity.digest()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("retained final receipt");
    assertThatThrownBy(() -> owner.readExact(request, reservation))
        .isInstanceOf(IllegalStateException.class);
    var originalPhysical = physicalImage();
    byte[] sessionKey = ascii(installation.sessionKey());
    byte[] originalSession = admin.get(sessionKey);
    assertThat(admin.pexpire(sessionKey, 0)).isTrue();
    assertThatThrownBy(() -> owner.retainCommittedBeforeCleanup(request, reservation, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> owner.readExact(request, reservation))
        .isInstanceOf(IllegalStateException.class);
    admin.set(sessionKey, originalSession);
    var retained = owner.retainCommittedBeforeCleanup(request, reservation, deadline());
    assertThat(retained.disposition()).isEqualTo("COMMITTED");
    assertThat(
            owner
                .retainCommittedBeforeCleanup(request, reservation, deadline())
                .canonicalReadback())
        .containsExactly(retained.canonicalReadback());
    assertThat(owner.readExact(request, reservation).canonicalReadback())
        .containsExactly(retained.canonicalReadback());
    assertThat(physicalImage()).isEqualTo(originalPhysical);
  }

  @Test
  void committedFinalAdmissionReplayAtomicallyRetainsPreviouslySplitExecutionEvidence()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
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
      commitHistoricalSplitReceipt(readback);
      var authorized =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT status, terminal_readback FROM"
                      + " game_session_original_new_capacity_execution WHERE execution_digest = ?",
                  readback.execution().digest());
      assertThat(authorized.get("status", String.class)).isEqualTo("AUTHORIZED");
      assertThat(authorized.get("terminal_readback", byte[].class)).isNull();

      inventory.commitOriginalNewFinalAdmission(readback);

      var retainedRow =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT status, terminal_readback FROM"
                      + " game_session_original_new_capacity_execution WHERE execution_digest = ?",
                  readback.execution().digest());
      assertThat(retainedRow.get("status", String.class)).isEqualTo("COMMITTED");
      assertThat(retainedRow.get("terminal_readback", byte[].class)).isNotNull();
      var retained =
          capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
      assertThat(retained.disposition()).isEqualTo("COMMITTED");
      assertThat(retained.physicalDigest()).isEqualTo("sha256:" + readback.finalSessionSha256());
      byte[] exactProof = retained.canonicalReadback();

      inventory.commitOriginalNewFinalAdmission(readback);

      assertThat(
              capacityOwner()
                  .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                  .canonicalReadback())
          .containsExactly(exactProof);
    }
  }

  @Test
  void lostTopologyCannotBeReallocatedDuringPositiveRetention() throws Exception {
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
    fixture
        .dsl()
        .transaction(configuration -> {
          var damaged = org.jooq.impl.DSL.using(configuration);
          // Simulate lost durable topology, not an authorized mapping retirement.
          damaged.execute("SET LOCAL session_replication_role = replica");
          damaged.execute("DELETE FROM game_session_canonical_tenant_gameplay_tag");
        });
    var physical = physicalImage();
    assertThatThrownBy(() ->
            capacityOwner()
                .retainCommittedBeforeCleanup(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("Retained capacity execution mapping is unavailable");
    assertThat(
            fixture
                .dsl()
                .fetchCount(org.jooq.impl.DSL.table("game_session_canonical_tenant_gameplay_tag")))
        .isZero();
    assertThat(physicalImage()).isEqualTo(physical);
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(committed);
  }

  @Test
  void committedRedisWinnerMustAcquireFullPositiveSqlRetentionBeforeActualHandoff()
      throws Exception {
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
    // A lost SQL completion keeps the durable provisional fence: STOP cannot race retention.
    assertThatThrownBy(() -> fixture.dsl().execute("UPDATE game_instances SET status='STOPPED'"))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("runtime row is fenced");
    // No SQL final receipt was retained by the interrupted final caller.
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT original_new_final_session_sha256 FROM"
                        + " game_session_canonical_binding_transition WHERE transition_id=?",
                    fixture.transitionId())
                .get(0, String.class))
        .isNull();
    var original = regionBinding.installation();
    var pinned = source;
    admin.pexpire(ascii(original.grant.key()), 0);
    byte[] servingSessionKey = ascii(installation.sessionKey());
    byte[] servingSession = admin.get(servingSessionKey);
    assertThat(servingSession).containsExactly(committed);
    assertThat(admin.pexpire(servingSessionKey, 0)).isTrue();
    try {
      assertThatThrownBy(this::actualTransferHandoff)
          .isInstanceOf(CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class)
          .hasCauseInstanceOf(IllegalStateException.class)
          .hasStackTraceContaining("Original NEW final admission Redis readback is unavailable");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      """
                      SELECT state FROM game_session_region_owner_transfer
                      WHERE tenant_id=? AND game_instance_id=? AND region_id=?
                        AND old_owner_id=? AND old_owner_fence=?
                      """,
                      original.status.tenantId(),
                      original.status.gameInstanceId(),
                      original.status.regionId(),
                      original.status.ownerInstanceId(),
                      original.status.executorFence().longValueExact())
                  .get(0, String.class))
          .isEqualTo("FROZEN");
      assertThatThrownBy(() -> probeGuardedReplacement("successor-without-positive-serving-proof"))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains("Region transfer must complete with owner installation");
              });
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_canonical_binding_transition WHERE"
                          + " transition_id=?",
                      fixture.transitionId())
                  .get(0, String.class))
          .isEqualTo("PROVISIONAL");
      assertThat(
              new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
                  .find(original.source)
                  .orElseThrow())
          .isEqualTo(original.status);
    } finally {
      admin.set(servingSessionKey, servingSession);
    }
    // The refused contender acquired this lease, but its grant may already have expired.
    byte[] regionLeaseKey = ascii(original.grant.key());
    admin.pexpire(regionLeaseKey, 0);
    assertThat(admin.get(regionLeaseKey)).isNull();
    var successor = actualTransferHandoff();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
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
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .disposition())
        .isEqualTo("COMMITTED");
    assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(committed);
    var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), pinned);
    assertThat(retained.transitionStatus())
        .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    assertThat(retained.candidate()).isEqualTo(pinned.candidate());
    assertThat(retained.finalReceipt().orElseThrow().finalSessionSha256())
        .isEqualTo(
            net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution.sha256(
                committed));
    assertThat(
            inventory
                .readRegionTransferOriginalSource(fixture.transitionId(), retained)
                .finalReceipt())
        .isEqualTo(retained.finalReceipt());
    assertThatThrownBy(() -> inventory.readProvisionalCasEvidence(fixture.transitionId()))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("A first binding cannot proceed while an active controller exists");
    assertThatThrownBy(
            () -> inventory.readRegionTransferOriginalSource(UUID.randomUUID(), retained))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("Region transfer changed its original transition");
  }

  @Test
  void retainedClosedProofSurvivesControlledServingRemovalAndStillRejectsDelayedFinal()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    var owner = capacityOwner();
    owner.closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    var retained = owner.readExact(controlledCapacity.request(), controlledCapacity.reservation());
    byte[] candidateBefore = admin.dump(ascii(installation.sessionKey()));
    assertThat(candidateBefore).isNotNull();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template()) {
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      source, template, account, issuer, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(admin.hget(ascii(capacityKey(assignment)), ascii("state")))
        .containsExactly(ascii("CLOSED"));
    assertThat(admin.dump(ascii(installation.sessionKey()))).containsExactly(candidateBefore);
    // Controlled physical retirement only. The existing genuine never-admitted owner accepts
    // untouched PREPARED attempts, not this already-acknowledged PROVISIONAL candidate.
    controlledRemoveServingKeys(source, assignment);
    String rows = sqlImage();
    var physical = physicalImage();

    owner.closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());

    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
    var replay = owner.readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(replay.disposition()).isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
    assertThat(replay.canonicalReadback()).containsExactly(retained.canonicalReadback());
    assertThat(replay.currentOwnerId()).isEqualTo(retained.currentOwnerId());
    assertThat(replay.currentOwnerFence()).isEqualTo(retained.currentOwnerFence());
    assertThat(replay.execution().selectedOwnerFence())
        .isEqualTo(controlledCapacity.selectedOwnerFence());
    assertThat(admin.type(ascii(installation.sessionKey()))).isEqualTo("none");
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(retained.canonicalReadback());
  }

  @Test
  void concurrentExactClosuresReplayIdenticalRetainedProof() throws Exception {
    repairAccountMember();
    bridge();
    var firstOwner = capacityOwner();
    var secondOwner = capacityOwner();
    var start = new java.util.concurrent.CountDownLatch(1);
    var callers = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var first =
          callers.submit(() -> {
            start.await();
            firstOwner.closeOriginalAttempt(
                controlledCapacity.request(), controlledCapacity.reservation());
            return true;
          });
      var second =
          callers.submit(() -> {
            start.await();
            secondOwner.closeOriginalAttempt(
                controlledCapacity.request(), controlledCapacity.reservation());
            return true;
          });
      start.countDown();
      assertThat(first.get(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(second.get(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    } finally {
      callers.shutdownNow();
    }

    var retained =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(retained.disposition()).isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
    assertThat(retained.canonicalReadback()).isNotEmpty();
    var row =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT status, terminal_readback FROM game_session_original_new_capacity_execution"
                    + " WHERE execution_digest = ?",
                retained.execution().digest());
    assertThat(row.get("status", String.class)).isEqualTo("CLOSED");
    assertThat(row.get("terminal_readback", byte[].class))
        .containsExactly(retained.canonicalReadback());
  }

  @Test
  void retainedClosedProofRequiresItsExactTombstoneAndReservationFence() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    capacityOwner()
        .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    var original = controlledCapacity.reservation();
    var changedFence =
        new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result(
            original.identity(),
            original.admissionAttemptId(),
            original.capacityRearmFence(),
            original.mutationDigest(),
            original.reservationId(),
            original.reservationFence() + 1,
            original.expiresAt(),
            original.state(),
            original.snapshotIdentity(),
            original.evaluationIdentity());
    assertThatThrownBy(() -> capacityOwner().readExact(controlledCapacity.request(), changedFence))
        .isInstanceOf(IllegalStateException.class);
    String rows = sqlImage();
    admin.del(ascii(capacityKey(assignment)));
    assertThatThrownBy(() -> capacityOwner().readExact(controlledCapacity.request(), original))
        .isInstanceOf(IllegalStateException.class);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var bound = raw.bindCapacityExecution(controlledCapacity)) {
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(
                      source,
                      bound,
                      controlledAccountOpen(),
                      issuerOpen(),
                      controlledCapacity,
                      deadline()))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(admin.type(ascii(capacityKey(assignment)))).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(rows);
  }

  @Test
  void closedExecutionRejectsContradictoryFinalSqlReceiptWithoutLosingItsRetainedProof()
      throws Exception {
    repairAccountMember();
    bridge();
    capacityOwner()
        .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    var retained =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    String rows = sqlImage();
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_canonical_binding_transition SET"
                        + " original_new_final_session_sha256 = ?,"
                        + " original_new_capacity_execution_digest = ?,"
                        + " original_new_admission_at_ms = ?,"
                        + " original_new_continuity_expires_at_ms = ?,"
                        + " original_new_session_duration_ms = ? WHERE transition_id = ?",
                    "a".repeat(64),
                    controlledCapacity.digest(),
                    CLOCK.millis(),
                    CLOCK.millis() + 1000,
                    1000L,
                    fixture.transitionId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining(
            "Original NEW final receipt requires its exact authorized capacity execution");
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(retained.canonicalReadback());
  }

  @Test
  void physicalClosureBeforeSqlProofRetentionRemainsIndeterminateEvenAfterServingRemoval()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    assertThat(
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    ownerClient, catalog, CLOCK, tags)
                .closeCapacityExecutionOnce(controlledCapacity, source.candidate(), assignment))
        .isEqualTo(4);
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    controlledRemoveServingKeys(source, assignment);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest = ?",
                    controlledCapacity.digest())
                .get(0, String.class))
        .isEqualTo("AUTHORIZED");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void pausedCloseOnlyRetainsAnExactAlreadyCommittedOriginal(boolean applied) throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    String finalDigest = null;
    if (applied) {
      try (var credential =
              new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
          var template = credential.template();
          var actual =
              finalOwner()
                  .finalizeOriginalNewOnce(
                      source,
                      template,
                      controlledAccountOpen(),
                      issuerOpen(),
                      controlledCapacity,
                      deadline())) {
        finalDigest = actual.finalSessionSha256();
      }
    }
    var binding = source.candidate().bindingIdentity();
    assertThat(
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_region_runtime_status SET paused=TRUE"
                        + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?"
                        + " AND owner_instance_id=? AND executor_fence=?",
                    binding.tenantId(),
                    binding.gameInstanceId(),
                    binding.regionId(),
                    controlledCapacity.selectedOwnerId(),
                    controlledCapacity.selectedOwnerFence()))
        .isEqualTo(1);
    var physical = physicalImage();
    var rows = sqlImage();
    var owner = capacityOwner();
    assertThatThrownBy(() ->
            owner.closeOriginalAttempt(
                controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(physicalImage()).isEqualTo(physical);
    if (applied) {
      var retained =
          owner.readExact(controlledCapacity.request(), controlledCapacity.reservation());
      assertThat(retained.disposition()).isEqualTo("COMMITTED");
      assertThat(retained.physicalDigest()).isEqualTo("sha256:" + finalDigest);
    } else {
      assertThat(sqlImage()).isEqualTo(rows);
    }
  }

  @Test
  void recreatedCapacityOwnerRetainsCommittedSqlBeforeServingCleanup() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    String finalDigest;
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
      finalDigest = actual.finalSessionSha256();
    }
    // A recreated owner can read the retained positive immediately after the receipt commits.
    String rows = sqlImage();
    var physical = physicalImage();
    var retained =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(retained.disposition()).isEqualTo("COMMITTED");
    assertThat(retained.physicalDigest()).isEqualTo("sha256:" + finalDigest);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    controlledRemoveServingKeys(source, assignment);
    var replay =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(replay.canonicalReadback()).containsExactly(retained.canonicalReadback());
    assertThat(
            capacityOwner()
                .retainCommittedBeforeCleanup(
                    controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(retained.canonicalReadback());
  }

  @Test
  void actualFinalBeforeAccountFenceRetainsPhysicalPositiveButRecoveryRemainsIndeterminate()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      // This is the real physical FINAL, not an injected SQL or Redis positive receipt.
      byte[] finalBytes = admin.get(ascii(installation.sessionKey()));
      assertThat(finalBytes).containsExactly(actual.exactCanonicalBytes());
      assertThat(
              net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution.sha256(
                  finalBytes))
          .isEqualTo(actual.finalSessionSha256());
      var pending =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT status, original_new_final_session_sha256 FROM"
                      + " game_session_canonical_binding_transition WHERE transition_id=?",
                  fixture.transitionId());
      assertThat(pending.get("status", String.class)).isEqualTo("PROVISIONAL");
      assertThat(pending.get("original_new_final_session_sha256", String.class)).isNull();
      // The crash window intentionally precedes SQL commit. Physical FINAL is positive evidence,
      // but the Account-facing reader requires COMMITTED and must not expose it as final-readable.
      String beforeReader = sqlImage();
      var physicalBeforeFence = physicalImage();
      assertThatThrownBy(
              () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW transition is not final-readable");
      assertThat(sqlImage()).isEqualTo(beforeReader);
      assertThat(physicalImage()).isEqualTo(physicalBeforeFence);
      assertThat(inventory.readOriginalNewFinalAdmissionSource(decision).transitionStatus())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL);
      var barrier = new CanonicalGameplayAccountAdmissionBarrierRepository(fixture.dsl());
      var intent =
          barrier.beginFenceIntent(
              source.candidate().bindingIdentity().accountId(), UUID.randomUUID());
      assertThat(intent.state().name()).isEqualTo("ACQUISITION_INTENT");
      assertThat(barrier.readFinalObservation(intent.operationId())).isEmpty();
      assertThat(intent.cohortRows())
          .filteredOn(row ->
              row.kind() == CanonicalGameplayAccountAdmissionFenceIntent.CohortKind.TRANSITION
                  && row.sourceKey().equals(fixture.transitionId().toString()))
          .hasSize(1);
      assertThat(physicalImage()).isEqualTo(physicalBeforeFence);
      String rows = sqlImage();
      var physical = physicalImage();
      for (int attempt = 0; attempt < 2; attempt++) {
        // Current authority deliberately cannot promote this historical positive through a
        // newer frozen Account cohort. A future receipt-only recovery owner needs its own proof.
        assertThatThrownBy(() ->
                new CanonicalGameplayBindingInventoryRepository(fixture.dsl())
                    .commitOriginalNewFinalAdmission(actual))
            .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
            .hasMessage("Account-fence acquisition intent blocks a new binding transition");
        assertThatThrownBy(() ->
                new CanonicalGameplayBindingInventoryRepository(fixture.dsl())
                    .readOriginalNewFinalAdmissionSource(decision))
            .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
            .hasMessage("Account-fence acquisition intent blocks a new binding transition");
        assertThatThrownBy(() ->
                capacityOwner()
                    .retainCommittedBeforeCleanup(
                        controlledCapacity.request(), controlledCapacity.reservation()))
            .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
        assertThatThrownBy(() ->
                capacityOwner()
                    .closeOriginalAttempt(
                        controlledCapacity.request(), controlledCapacity.reservation()))
            .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
        assertThatThrownBy(() ->
                capacityOwner()
                    .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
            .isInstanceOf(IllegalStateException.class);
        // This remains the SQL-commit guard; the source/commit assertions above independently
        // prove that the newer Account fence prevents reconciliation of the physical positive.
        assertThatThrownBy(
                () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
            .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
            .hasMessage("Original NEW transition is not final-readable");
        assertThat(sqlImage()).isEqualTo(rows);
        assertThat(physicalImage()).isEqualTo(physical);
        assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(finalBytes);
        var frozen = barrier.readCurrentFenceIntent(intent.operationId());
        assertThat(frozen.state()).isEqualTo(intent.state());
        assertThat(frozen.inventorySnapshotRevision())
            .isEqualTo(intent.inventorySnapshotRevision());
        assertThat(frozen.cohortDigest()).isEqualTo(intent.cohortDigest());
        assertThat(frozen.operationFence()).isEqualTo(intent.operationFence());
        assertThat(frozen.plannedAccountAdmissionFence())
            .isEqualTo(intent.plannedAccountAdmissionFence());
        assertThat(frozen.cohortRows()).usingRecursiveComparison().isEqualTo(intent.cohortRows());
        assertThat(frozen.barrierTargetDigest()).isEqualTo(intent.barrierTargetDigest());
        assertThat(frozen.barrierTargets())
            .usingRecursiveComparison()
            .isEqualTo(intent.barrierTargets());
      }
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                          + " execution_digest=?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("AUTHORIZED");
    }
  }

  @Test
  void missingCommittedServingEvidenceCannotReleaseOriginalOwnerCustody() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      commitHistoricalSplitReceipt(actual);
      var retained = inventory.readRegionTransferOriginalSource(fixture.transitionId(), source);
      assertThat(retained.finalReceipt())
          .hasValueSatisfying(receipt ->
              assertThat(receipt.finalSessionSha256()).isEqualTo(actual.finalSessionSha256()));
    }
    var original = regionBinding.installation();
    var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    admin.pexpire(ascii(original.grant.key()), 0L);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
    assertThat(admin.get(ascii(installation.sessionKey()))).isNotNull();
    assertThatThrownBy(this::actualTransferHandoff)
        .as("an existing serving session cannot substitute for missing SQL retention")
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage("Original NEW capacity execution is indeterminate")
        .hasStackTraceContaining(
            "CanonicalGameplayOriginalNewCapacityExecutionOwner.requireRetainedCommittedOriginal");
    assertThat(admin.get(ascii(original.grant.key())))
        .as("refused handoff leaves the expired region grant absent")
        .isNull();
    assertThat(admin.del(ascii(installation.sessionKey()))).isEqualTo(1L);
    String rows = sqlImage();
    var physical = physicalImage();
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner()
                .retainCommittedBeforeCleanup(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(statusRepository.find(original.source)).contains(original.status);
    assertThatThrownBy(() -> replaceRegionOwner("successor-with-missing-committed-evidence"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> probeGuardedReplacement("successor-with-missing-committed-evidence"))
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("Region owner replacement lacks exact transfer custody");
            });
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void admittedLogoutIntentRequiresActualFinalAndReplaysAfterServingStateDisappears()
      throws Exception {
    repairAccountMember();
    bridge();
    var provisional = inventory.readOriginalNewFinalAdmissionSource(decision);
    var intents = new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(fixture.dsl());
    var logout = UUID.randomUUID();
    assertThatThrownBy(
            () -> intents.prepare(logout, provisional, controlledCapacity, new byte[] {1}))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                provisional.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    provisional,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
    }
    var admitted = inventory.readOriginalNewFinalAdmissionSource(decision);
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    var sessionKey =
        CanonicalGameplaySessionRedisKeys.session(
            assignment, admitted.candidate().bindingIdentity().bindingRef());
    var execution = controlledCapacity;
    var physical = physicalImage();
    byte[] observed = admin.get(ascii(sessionKey));
    // A selected movement holds these SHARE locks through its batch transaction. The closing
    // marker must not commit while that transaction may still create a new durable selection.
    try (var holder =
        java.sql.DriverManager.getConnection(
            databaseSettings().url(),
            databaseSettings().username(),
            databaseSettings().password())) {
      holder.setSchema(fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class));
      holder.setAutoCommit(false);
      org.jooq
          .impl
          .DSL
          .using(holder, org.jooq.SQLDialect.POSTGRES)
          .fetchSingle(
              "SELECT t.transition_id FROM game_session_canonical_binding_transition t"
                  + " JOIN game_session_canonical_gameplay_binding_inventory b"
                  + " ON b.transition_id = t.transition_id"
                  + " WHERE t.transition_id = ? FOR SHARE OF t, b",
              execution.transitionId());
      assertThatThrownBy(() -> intents.prepare(logout, admitted, execution, observed))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
      assertThat(intents.find(execution.digest())).isEmpty();
      holder.rollback();
    }
    var retained = intents.prepare(logout, admitted, execution, observed);
    assertThat(retained.originalFinalSessionSha256())
        .isEqualTo(admitted.finalReceipt().orElseThrow().finalSessionSha256());
    assertThat(intents.prepare(logout, admitted, execution, observed)).isEqualTo(retained);
    assertThatThrownBy(() -> intents.prepare(UUID.randomUUID(), admitted, execution, observed))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThatThrownBy(() -> intents.prepare(logout, admitted, execution, new byte[] {1}))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThatThrownBy(
            () -> capacityOwner().requireAdmittedLogoutFence(logout, execution, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(physicalImage()).isEqualTo(physical);
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "DELETE FROM game_session_original_new_admitted_logout_intent WHERE"
                        + " logout_id = ?",
                    logout))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    var binding = admitted.candidate().bindingIdentity();
    var ref = binding.bindingRef();
    try (var script =
        getClass()
            .getResourceAsStream("/redis/lua/game-session-original-new-admitted-logout.lua")) {
      assertThat(script).isNotNull();
      assertThat(
              admin.<Long>eval(
                  java.util.Objects.requireNonNull(script).readAllBytes(),
                  ScriptOutputType.INTEGER,
                  new byte[][] {
                    ascii(sessionKey),
                    ascii(CanonicalGameplaySessionRedisKeys.characterIndex(assignment, ref)),
                    ascii(CanonicalGameplaySessionRedisKeys.accountTenantIndex(assignment, ref)),
                    ascii(CanonicalGameplaySessionRedisKeys.tenantIndex(assignment, ref)),
                    ascii(capacityKey(assignment))
                  },
                  ascii(binding.tenantId().toString()),
                  ascii(binding.accountId().toString()),
                  ascii(binding.playableStateNamespaceId().toString()),
                  ascii(binding.characterId().toString()),
                  ascii(binding.gameInstanceId().toString()),
                  ascii(binding.sessionId()),
                  ascii(retained.bindingGeneration().toString()),
                  ascii(assignment.tenantGameplayTag()),
                  ascii(retained.executionDigest()),
                  ascii(logout.toString()),
                  ascii(Long.toString(deadline())),
                  execution.canonicalBytes(),
                  ascii(retained.originalSessionSha1()),
                  ascii("DISPATCH")))
          .isEqualTo(1L);
    }
    var fenced = physicalImage();
    var sql = sqlImage();
    capacityOwner().requireAdmittedLogoutFence(logout, execution, deadline());
    var ownerWithoutLogoutDescriptor =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            fixture.dsl(),
            ownerClient,
            RedisScriptCatalog.fromContributions(List.of()),
            CLOCK,
            tags);
    assertThatThrownBy(() ->
            ownerWithoutLogoutDescriptor.requireAdmittedLogoutFence(logout, execution, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner().requireAdmittedLogoutFence(UUID.randomUUID(), execution, deadline()))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThat(physicalImage()).isEqualTo(fenced);
    assertThat(sqlImage()).isEqualTo(sql);
    controlledRemoveServingKeys(admitted, assignment);
    assertThatThrownBy(
            () -> capacityOwner().requireAdmittedLogoutFence(logout, execution, deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(fixture.dsl())
                .readExact(execution.digest(), logout))
        .isEqualTo(retained);
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .disposition())
        .isEqualTo("COMMITTED");
  }
}
