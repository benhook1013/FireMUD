package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.CommandType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionOwnerTransferRepository.VerificationObservationExpiredException;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.ExecuteContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DefaultExecuteListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanonicalGameplayRegionTransferMixedInventoryIntegrationTest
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

  private static boolean isSealObservationCommitRefusal(DataAccessException failure) {
    if (!"Cannot commit transaction".equals(failure.getMessage())
        || !(failure.getCause() instanceof IllegalStateException held)
        || !"Normal region owner transfer is held".equals(held.getMessage())) {
      return false;
    }
    var origin = held.getStackTrace();
    String repository = CanonicalGameplayRegionOwnerTransferRepository.class.getName();
    String connection =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.class.getName() + "$OwnedConnection";
    // Deliberately match the repository's seal callback invoked by the owned connection
    // before JDBC commit, not an arbitrary matching message from a later stage.
    return origin.length >= 3
        && origin[0].getClassName().equals(repository)
        && origin[0].getMethodName().equals("unavailable")
        && origin[1].getClassName().equals(repository)
        && origin[1].getMethodName().startsWith("lambda$sealDispatch$")
        && origin[2].getClassName().equals(connection)
        && origin[2].getMethodName().startsWith("lambda$new$");
  }

  @Test
  void onlyRecognizesAnExactPrecommitSealRefusal() {
    var held = new IllegalStateException("Normal region owner transfer is held");
    String repository = CanonicalGameplayRegionOwnerTransferRepository.class.getName();
    String connection =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.class.getName() + "$OwnedConnection";
    held.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement(repository, "unavailable", null, -1),
          new StackTraceElement(repository, "lambda$sealDispatch$0", null, -1),
          new StackTraceElement(connection, "lambda$new$0", null, -1)
        });
    assertThat(
            isSealObservationCommitRefusal(
                new DataAccessException("Cannot commit transaction", held)))
        .isTrue();
    assertThat(
            isSealObservationCommitRefusal(
                new DataAccessException("Cannot rollback transaction", held)))
        .isFalse();
    assertThat(
            isSealObservationCommitRefusal(
                new DataAccessException(
                    "Cannot commit transaction",
                    new java.sql.SQLException("commit acknowledgement unavailable"))))
        .isFalse();
    assertThat(
            isSealObservationCommitRefusal(
                new DataAccessException(
                    "Cannot commit transaction", new IllegalStateException(held.getMessage()))))
        .isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void calibratesMixedRetainedExecutionHandoffAndRefusesLastMarkerLoss(boolean loseLastMarker)
      throws Exception {
    calibrateMixedRetainedExecutionHandoff(loseLastMarker, 3);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void transfersTwoIndependentOriginsWithOptionalCapturedExecution(boolean captureExecution)
      throws Exception {
    try (var proof = new TransferSqlProof(OtherCandidate.INCLUDE)) {
      var otherDecision = proof.otherDecision;
      assertThat(otherDecision.bindingDecisionId()).isNotEqualTo(proof.execution.transitionId());
      assertThat(otherDecision.candidate().characterId())
          .isNotEqualTo(proof.admission.candidate().bindingIdentity().characterId());
      assertThat(otherDecision.candidate().sessionId())
          .isNotEqualTo(proof.admission.candidate().bindingIdentity().sessionId());
      var otherRegion = proof.otherRegion;
      assertThat(
              CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(
                  otherRegion.installation().source, proof.scope))
          .isTrue();
      assertThat(otherRegion.installation().source.lifecycleRequest().readRequestId())
          .isNotEqualTo(proof.scope.lifecycleRequest().readRequestId());
      assertThat(otherRegion.installation().grant.tokenCorrelation())
          .isEqualTo(proof.region.installation().grant.tokenCorrelation());
      assertThat(otherRegion.installation().status.executorFence())
          .isEqualTo(proof.prior.executorFence());

      var otherAdmission = proof.otherAdmission;
      var otherCapacity =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(
              otherAdmission, proof.clock);
      if (captureExecution) proof.precharge(proof.execution);
      var firstOrigin =
          proof
              .capacity(proof.sql)
              .prepareOrigin(proof.admission, proof.execution.request(), transferDeadline());
      var secondOrigin =
          proof
              .capacity(proof.sql)
              .prepareOrigin(otherAdmission, otherCapacity.request(), transferDeadline());
      assertThat(firstOrigin.transitionId()).isNotEqualTo(secondOrigin.transitionId());
      assertThat(firstOrigin.digest()).isNotEqualTo(secondOrigin.digest());
      assertThat(firstOrigin.candidateDigest()).isNotEqualTo(secondOrigin.candidateDigest());
      assertThat(firstOrigin.candidate().bindingIdentity().tenantId())
          .isEqualTo(secondOrigin.candidate().bindingIdentity().tenantId());
      assertThat(firstOrigin.candidate().bindingIdentity().gameInstanceId())
          .isEqualTo(secondOrigin.candidate().bindingIdentity().gameInstanceId());
      assertThat(firstOrigin.candidate().bindingIdentity().regionId())
          .isEqualTo(secondOrigin.candidate().bindingIdentity().regionId());
      assertThat(
              proof
                  .sql
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_origin")
                  .get(0, Long.class))
          .isEqualTo(2L);
      if (captureExecution) proof.freezeWithCommittedOriginExecution(firstOrigin);
      var observationLatency = Duration.ofMillis(5);
      var regionAttestor =
          new CanonicalGameplayControlledRegionTransferObservationFixture(
              proof.clock, Duration.ofSeconds(30), observationLatency);
      var originAttestor =
          new CanonicalGameplayControlledOriginTransferObservationFixture(
              proof.clock, observationLatency);
      var originTransfers = new CanonicalGameplayCapacityOriginTransferRepository(proof.transfers);
      var transfer =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql,
              proof.clock,
              proof.transfers,
              proof.capacity(proof.sql),
              regionAttestor.receiver(proof.transfers, proof.tags),
              originAttestor.receiver(originTransfers, proof.tags));

      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        assertThat(connection.sync().pexpire(ascii(proof.region.installation().grant.key()), 0L))
            .isTrue();
      }
      long deadline = transferDeadline();
      long start = System.nanoTime();
      var installed =
          CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
              proof.sql,
              proof.redis,
              proof.coordinationUri,
              proof.scripts,
              proof.region.installation(),
              proof.upstream.resolver,
              transfer,
              deadline);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
      int observationCount = regionAttestor.observationCount() + originAttestor.observationCount();
      int signedOriginObservationCount = originAttestor.observationCount();
      if (captureExecution) {
        assertThat(regionAttestor.observationCount()).isPositive();
      } else {
        assertThat(regionAttestor.observationCount()).isZero();
      }
      assertThat(signedOriginObservationCount).isPositive();
      assertThat(elapsed).isGreaterThanOrEqualTo(observationLatency.multipliedBy(observationCount));
      assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
      LOGGER.info(
          "Two-origin transfer (captured execution={}) completed in {} ms with {} signed origin"
              + " observations and {} total signed observations",
          captureExecution,
          elapsed.toMillis(),
          signedOriginObservationCount,
          observationCount);
      assertThat(proof.clock.millis()).isLessThan(deadline);
      assertThat(installed.status.executorFence()).isGreaterThan(proof.prior.executorFence());
      assertThat(proof.currentOwner()).isEqualTo(installed.status);

      UUID transferId =
          proof
              .sql
              .fetchSingle(
                  "SELECT transfer_id FROM game_session_region_owner_transfer WHERE tenant_id=? AND"
                      + " game_instance_id=? AND region_id=? AND state='COMPLETED'",
                  proof.scope.tenantId(),
                  proof.scope.gameInstanceId(),
                  proof.scope.regionId())
              .get(0, UUID.class);
      var transferRows =
          proof.sql.fetch(
              "SELECT origin_digest,captured_state,fence_readback,incarnation_digest,verified_round"
                  + " FROM game_session_capacity_origin_transfer_item WHERE transfer_id=?",
              transferId);
      assertThat(transferRows).hasSize(2);
      assertThat(transferRows.getValues("origin_digest", String.class))
          .containsExactlyInAnyOrder(firstOrigin.digest(), secondOrigin.digest());
      assertThat(transferRows.getValues("captured_state", String.class))
          .containsExactlyInAnyOrder(captureExecution ? "DISPATCH_CLAIMED" : "OPEN", "OPEN");
      assertThat(transferRows.getValues("fence_readback", byte[].class))
          .allSatisfy(value -> assertThat(value).isNotNull().isNotEmpty());
      assertThat(transferRows.getValues("incarnation_digest", String.class))
          .allSatisfy(value -> assertThat(value).isNotNull());
      assertThat(transferRows.getValues("verified_round", UUID.class))
          .allSatisfy(value -> assertThat(value).isNotNull());

      var retainedOrigins =
          proof.sql.fetch(
              "SELECT * FROM game_session_original_new_capacity_origin ORDER BY origin_digest");
      assertThat(retainedOrigins).hasSize(2);
      assertThat(retainedOrigins.getValues("custody_owner_id", String.class))
          .containsOnly(installed.status.ownerInstanceId());
      assertThat(retainedOrigins.getValues("custody_owner_fence", Long.class))
          .containsOnly(installed.status.executorFence().longValueExact());
      assertThat(retainedOrigins.getValues("custody_transfer_id", UUID.class))
          .containsOnly(transferId);
      if (captureExecution) {
        assertThat(proof.transfers.readCurrent(transferId, 0).controlState())
            .isEqualTo("COMPLETED");
        assertThat(proof.physicalExecutionState(proof.execution)).isEqualTo("COMMITTED");
      }
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        for (var row : retainedOrigins) {
          var origin = CanonicalGameplayCapacityOriginTransferRepository.decodeOrigin(row);
          Map<String, String> fields = new java.util.HashMap<>();
          connection
              .sync()
              .hgetall(ascii(origin.redisKey()))
              .forEach((key, value) ->
                  fields.put(
                      new String(key, StandardCharsets.US_ASCII),
                      new String(value, StandardCharsets.US_ASCII)));
          assertThat(fields)
              .containsExactlyInAnyOrderEntriesOf(
                  Map.of(
                      "origin", origin.digest(),
                      "owner", installed.status.ownerInstanceId(),
                      "fence", installed.status.executorFence().toString(),
                      "state", row.get("state", String.class)));
          assertThat(connection.sync().pttl(ascii(origin.redisKey()))).isEqualTo(-1L);
        }
      }
    }
  }

  private static final Logger LOGGER =
      LoggerFactory.getLogger(CanonicalGameplayRegionTransferMixedInventoryIntegrationTest.class);

  @Test
  void dispatchesTwoFreshFencesBeyondTheFirstRetainedPage() throws Exception {
    int pageSize = CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE;
    try (var proof =
        new TransferSqlProof(
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      var leases =
          new CanonicalGameplayRegionLeaseRedisOwner(
              proof.redis, proof.coordinationUri, proof.scripts);
      var original = proof.region.installation();
      // Use the normal authorization owner for each candidate while its Account and
      // issuer evidence is fresh; no injected dispatch or synthetic Redis fence.
      for (int ordinal = 0; ordinal < pageSize + 2; ordinal++) {
        leases.renew(original.grant, Duration.ofSeconds(30));
        var selection = proof.newCalibrationSelection();
        var execution = selection.execution();
        var source = proof.sourceFor(execution);
        proof.precharge(execution);
        try (var credential =
                new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                    source.candidate(), proof.clock);
            var raw = credential.template();
            var template = raw.bindCapacityExecution(execution)) {
          var account = proof.controlledAccountOpen(source);
          var issuer = proof.issuerOpen(selection.issuerOperationId());
          assertThat(proof.authorizeAccountSend(execution))
              .isEqualTo(SendDisposition.AUTHORIZE_NEW);
          proof
              .capacity(proof.sql)
              .authorize(source, template, account, issuer, execution, transferDeadline());
        }
        assertThat(proof.executionState(execution)).isEqualTo("AUTHORIZED");
      }

      UUID transferId = proof.begin();
      assertThat(proof.stageFencedPage(transferId)).hasSize(pageSize);
      var remaining =
          proof.transfers.within(
              transferDeadline(), ignored -> proof.transfers.capture(transferId));
      assertThat(remaining)
          .extracting(item -> item.ordinal())
          .containsExactly((long) pageSize, (long) pageSize + 1);
      for (var item : remaining) {
        var before =
            proof.sql.fetchSingle(
                "SELECT fence_dispatch_id, fence_readback FROM"
                    + " game_session_region_owner_transfer_item WHERE transfer_id=? AND"
                    + " target_ordinal=?",
                transferId,
                item.ordinal());
        assertThat(before.get("fence_dispatch_id", UUID.class)).isNull();
        assertThat(before.get("fence_readback", byte[].class)).isNull();
      }
      var firstPage =
          proof.sql.fetch(
              "SELECT fence_dispatch_id, encode(fence_readback,'hex')"
                  + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?"
                  + " AND target_ordinal<? ORDER BY target_ordinal",
              transferId,
              pageSize);
      assertThat(firstPage).hasSize(pageSize);
      for (var retained : firstPage) {
        assertThat(retained.get(0, UUID.class)).isNotNull();
        assertThat(retained.get(1, String.class)).isNotEmpty();
      }
      String originalReceipts = proof.originalImage();

      // Let an actual bounded lease expire, then let the actual lease owner
      // issue a distinct current successor grant; no raw lease-key mutation.
      leases.renew(original.grant, Duration.ofMillis(100));
      try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
        org.awaitility.Awaitility.await()
            .atMost(Duration.ofSeconds(5))
            .until(() -> connection.sync().pttl(ascii(original.grant.key())) == -2L);
      }
      var identity =
          new RuntimeIdentity(
              "game-session-service",
              "second-page-dispatch",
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
      var attestor = new CanonicalGameplayControlledRegionTransferObservationFixture(proof.clock);
      var transfer =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              proof.sql,
              proof.clock,
              proof.transfers,
              proof.capacity(proof.sql),
              attestor.receiver(proof.transfers, proof.tags));
      var attemptDeadline = OperationDeadline.start(proof.clock, transferDeadline());
      var observationAttempt = attestor.newObservationAttempt();
      try {
        observationAttempt.call(() ->
            transfer.advanceWithSuccessorGrant(
                proof.scope,
                proof.prior,
                attemptDeadline,
                budget -> proof.requireCalibrationGrant(leases, grant, budget)));
        org.assertj.core.api.Assertions.fail("One advance must not verify both transfer pages");
      } catch (CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable expired) {
        if (!attemptDeadline.isExpired()) throw expired;
        // Expiry does not prove dispatch. The exact retained SQL and Redis receipts
        // below must still prove it completed; do not retry a potentially issued fence.
      } catch (
          CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.OperationCommandBudgetExpired
              expired) {
        // Redis command waits require a whole millisecond. This exact refusal still does not
        // prove dispatch; the same SQL and Redis receipt assertions below remain mandatory.
      } catch (
          CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException
              unavailable) {
        // A pre-observation expiry is not dispatch proof. Keep the original single advance
        // and require both retained dispatch receipts below.
        if (!(unavailable
                instanceof CanonicalGameplayProtectedIncarnationReceiver.ObservationWindowExhausted)
            && !mayRetryUndispatchedObservationExpiry(true, unavailable.getMessage())) {
          throw unavailable;
        }
      } catch (
          CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException rejected) {
        // The signed whole-millisecond cutoff may elapse before the monotonic deadline.
        // Accept only a proven expiry from this advance; the exact SQL and Redis receipts
        // below must still prove both later-page dispatches without repeating the call.
        boolean provenExpiry =
            attemptDeadline.isExpired() || observationAttempt.signedWindowElapsed();
        if (!isProvenObservationExpiry(provenExpiry, rejected.getMessage())) throw rejected;
      } catch (DataAccessException commitFailure) {
        // Only the repository's verification guard before JDBC commit can settle this branch.
        // The retained dispatch receipts still have to be read below.
        if (!isVerificationObservationCommitRefusal(commitFailure)) throw commitFailure;
      } catch (OperationDeadline.EpochCutoffUnavailable expired) {
        // The remaining fraction of a millisecond cannot represent a future epoch cutoff,
        // even before the monotonic deadline expires. Require the same retained dispatch
        // receipts below; cutoff exhaustion itself is not evidence and must not cause replay.
      } catch (IllegalStateException held) {
        // The ordinary paged hold or an exact freshness refusal during verification leaves the
        // completed dispatches intact. Neither replaces the SQL and Redis receipt checks below.
        if (!"Normal region handoff requires complete current transfer evidence"
                .equals(held.getMessage())
            && !isVerificationObservationExpiry(held)) {
          throw held;
        }
      }

      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT verification_complete FROM game_session_region_owner_transfer"
                          + " WHERE transfer_id=?",
                      transferId)
                  .get("verification_complete", Boolean.class))
          .isFalse();
      var dispatches = new java.util.HashSet<UUID>();
      for (var item : remaining) {
        var receipt =
            proof.sql.fetchSingle(
                "SELECT execution_digest, fence_dispatch_id, fence_apply_issued, fence_readback,"
                    + " fence_dispatch_incarnation, incarnation_digest FROM"
                    + " game_session_region_owner_transfer_item WHERE transfer_id=? AND"
                    + " target_ordinal=?",
                transferId,
                item.ordinal());
        assertThat(receipt.get("execution_digest", String.class))
            .isEqualTo(item.execution().digest());
        UUID dispatch = receipt.get("fence_dispatch_id", UUID.class);
        assertThat(dispatch).isNotNull();
        assertThat(dispatches.add(dispatch)).isTrue();
        assertThat(receipt.get("fence_apply_issued", Boolean.class)).isTrue();
        assertThat(receipt.get("incarnation_digest", String.class))
            .isNotEmpty()
            .isEqualTo(receipt.get("fence_dispatch_incarnation", String.class));
        var physical = proof.capacity(proof.sql).readTransferFence(item, transferDeadline());
        assertThat(physical.executionDigest()).isEqualTo(item.execution().digest());
        assertThat(physical.provesDispatchEnded(dispatch)).isTrue();
        assertThat(receipt.get("fence_readback", byte[].class))
            .isEqualTo(physical.canonicalReadback());
        assertThat(proof.physicalExecutionState(item.execution()))
            .isEqualTo("FENCED_INDETERMINATE");
        var retainedOwner = proof.transfers.readCurrent(transferId, item.ordinal());
        assertThat(retainedOwner.oldRegionOwnerId()).isEqualTo(proof.prior.ownerInstanceId());
        assertThat(retainedOwner.oldRegionOwnerFence())
            .isEqualTo(proof.prior.executorFence().longValueExact());
        assertThat(retainedOwner.controlState()).isEqualTo("FROZEN");
      }
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(proof.originalImage()).isEqualTo(originalReceipts);
      assertThat(
              proof.sql.fetch(
                  "SELECT fence_dispatch_id, encode(fence_readback,'hex')"
                      + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?"
                      + " AND target_ordinal<? ORDER BY target_ordinal",
                  transferId,
                  pageSize))
          .isEqualTo(firstPage);
    }
  }

  private static boolean isVerificationObservationCommitRefusal(DataAccessException failure) {
    if (!"Cannot commit transaction".equals(failure.getMessage())
        || !(failure.getCause() instanceof IllegalStateException held)
        || !isVerificationObservationExpiry(held)) {
      return false;
    }
    var origin = held.getStackTrace();
    String repository = CanonicalGameplayRegionOwnerTransferRepository.class.getName();
    String connection =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.class.getName() + "$OwnedConnection";
    return origin.length >= 4
        && origin[2].getClassName().equals(repository)
        && origin[2].getMethodName().startsWith("lambda$retainVerification$")
        && origin[3].getClassName().equals(connection)
        && origin[3].getMethodName().startsWith("lambda$new$");
  }

  private static boolean mayRetryPagedObservationCommitRefusal(
      boolean paged, DataAccessException failure) {
    return paged
        && (isSealObservationCommitRefusal(failure)
            || isVerificationObservationCommitRefusal(failure));
  }

  @Test
  void pagedRetryRecognizesOnlyAnExactPrecommitVerificationRefusal() {
    var held = new IllegalStateException("Normal region owner transfer is held");
    String repository = CanonicalGameplayRegionOwnerTransferRepository.class.getName();
    String connection =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.class.getName() + "$OwnedConnection";
    held.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement(repository, "unavailable", null, -1),
          new StackTraceElement(repository, "requireLiveObservation", null, -1),
          new StackTraceElement(repository, "lambda$retainVerification$0", null, -1),
          new StackTraceElement(connection, "lambda$new$0", null, -1),
          new StackTraceElement(repository, "retainVerification", null, -1)
        });
    var refused = new DataAccessException("Cannot commit transaction", held);
    assertThat(mayRetryPagedObservationCommitRefusal(true, refused)).isTrue();
    assertThat(mayRetryPagedObservationCommitRefusal(false, refused)).isFalse();
    assertThat(
            mayRetryPagedObservationCommitRefusal(
                true, new DataAccessException("Cannot rollback transaction", held)))
        .isFalse();
    assertThat(
            mayRetryPagedObservationCommitRefusal(
                true,
                new DataAccessException(
                    "Cannot commit transaction",
                    new java.sql.SQLException("commit acknowledgement unavailable"))))
        .isFalse();
    assertThat(
            mayRetryPagedObservationCommitRefusal(
                true,
                new DataAccessException(
                    "Cannot commit transaction", new IllegalStateException(held.getMessage()))))
        .isFalse();
  }

  private static boolean isVerificationObservationExpiry(IllegalStateException held) {
    var origin = held.getStackTrace();
    String repository = CanonicalGameplayRegionOwnerTransferRepository.class.getName();
    if (held instanceof VerificationObservationExpiredException) {
      return Arrays.stream(origin)
          .anyMatch(frame ->
              frame.getClassName().equals(repository)
                  && frame.getMethodName().equals("retainVerification"));
    }
    return "Normal region owner transfer is held".equals(held.getMessage())
        && origin.length >= 3
        && origin[0].getClassName().equals(repository)
        && origin[0].getMethodName().equals("unavailable")
        && origin[1].getClassName().equals(repository)
        && origin[1].getMethodName().equals("requireLiveObservation")
        && Arrays.stream(origin, 2, origin.length)
            .anyMatch(frame ->
                frame.getClassName().equals(repository)
                    && frame.getMethodName().equals("retainVerification"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qualifiesMixedRetainedInventoryAcrossThreePages(boolean loseLastMarker) throws Exception {
    calibrateMixedRetainedExecutionHandoff(
        loseLastMarker, 2 * CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE + 1);
  }

  @Test
  void pagedRetryRequiresProvenExpiryAndExactFailure() {
    String expiry = "Protected observation is expired or out of window";
    assertThat(mayRetryObservationRejection(true, true, expiry)).isTrue();
    assertThat(mayRetryObservationRejection(true, false, expiry)).isFalse();
    assertThat(mayRetryObservationRejection(false, true, expiry)).isFalse();
    assertThat(
            mayRetryObservationRejection(true, true, "Protected observation owner context changed"))
        .isFalse();
    assertThat(
            mayRetryObservationRejection(
                true, true, "Original NEW capacity execution is indeterminate"))
        .isFalse();
  }

  @Test
  void pagedRetryRequiresExplicitUndispatchedObservationExpiry() {
    String expiry = "Protected observation deadline expired";
    assertThat(mayRetryUndispatchedObservationExpiry(true, expiry)).isTrue();
    assertThat(mayRetryUndispatchedObservationExpiry(false, expiry)).isFalse();
    assertThat(
            mayRetryUndispatchedObservationExpiry(
                true, "Protected observation source is unavailable"))
        .isFalse();
    assertThat(
            mayRetryUndispatchedObservationExpiry(
                true, "Protected observation time window is invalid"))
        .isFalse();
  }

  private static boolean mayRetryUndispatchedObservationExpiry(boolean paged, String reason) {
    return paged && "Protected observation deadline expired".equals(reason);
  }

  private static boolean mayRetryObservationRejection(
      boolean paged, boolean expiryProven, String reason) {
    return paged && isProvenObservationExpiry(expiryProven, reason);
  }

  private static boolean isProvenObservationExpiry(boolean expiryProven, String reason) {
    return expiryProven && "Protected observation is expired or out of window".equals(reason);
  }

  private void calibrateMixedRetainedExecutionHandoff(boolean loseLastMarker, int cohortSize)
      throws Exception {
    try (var proof =
        new TransferSqlProof(
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
            TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
            TransferSqlProof.InitialCharge.DEFERRED)) {
      // The existing candidate anchors the region, but never enters this execution census.
      // Install the selected candidate only after building the independent cohort.
      List<OriginalNewCapacityExecution> undelivered = new ArrayList<>();
      for (int index = 1; index < cohortSize; index++) {
        var execution = proof.newIndependentControlledOriginExecution();
        proof.seedUndeliveredDispatch(execution);
        undelivered.add(execution);
      }
      var selection = proof.newCalibrationSelection();
      var selected = selection.execution();
      var selectedAdmission = proof.sourceFor(selected);
      proof.precharge(selected);
      try (var credential =
              new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                  selectedAdmission.candidate(), proof.clock);
          var raw = credential.template();
          var template = raw.bindCapacityExecution(selected)) {
        var account = proof.controlledAccountOpen(selectedAdmission);
        var issuer = proof.issuerOpen(selection.issuerOperationId());
        assertThat(proof.authorizeAccountSend(selected)).isEqualTo(SendDisposition.AUTHORIZE_NEW);
        proof
            .capacity(proof.sql)
            .authorize(selectedAdmission, template, account, issuer, selected, transferDeadline());
        UUID transferId;
        List<CanonicalGameplayRegionOwnerTransferRepository.Item> captured;
        try (var finalReadback =
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    proof.redis, proof.scripts, proof.clock, proof.tags)
                .finalizeOriginalNewOnce(
                    selectedAdmission, template, account, issuer, selected, transferDeadline())) {
          transferId = proof.begin();
          int pages =
              (cohortSize + CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE - 1)
                  / CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE;
          for (int page = 0; page < pages; page++) {
            proof.transfers.within(
                transferDeadline(), ignored -> proof.transfers.capture(transferId));
          }
          captured = new ArrayList<>();
          long cursor = -1;
          for (int page = 0; page < pages; page++) {
            long after = cursor;
            var items =
                proof.transfers.within(
                    transferDeadline(), ignored -> proof.transfers.page(transferId, after));
            assertThat(items)
                .hasSize(
                    Math.min(
                        CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE,
                        cohortSize - captured.size()));
            captured.addAll(items);
            cursor = items.getLast().ordinal();
          }
          List<String> expectedDigests = new ArrayList<>();
          expectedDigests.add(selected.digest());
          expectedDigests.addAll(
              undelivered.stream().map(OriginalNewCapacityExecution::digest).toList());
          assertThat(captured)
              .extracting(item -> item.execution().digest())
              .containsExactlyInAnyOrderElementsOf(expectedDigests);
          new CanonicalGameplayBindingInventoryRepository(proof.sql)
              .commitOriginalNewFinalAdmission(finalReadback);
        }
        assertThat(proof.executionState(selected)).isEqualTo("COMMITTED");
        String originalReceipts = proof.originalImage();
        if (cohortSize > CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE) {
          // Give each one-shot dispatch its own budget before measuring paged verification.
          // The small-cohort case still dispatches through advance within one deadline.
          for (var item : captured) proof.fence(item);
        }

        var observationLatency = Duration.ofMillis(5);
        var attestor =
            new CanonicalGameplayControlledRegionTransferObservationFixture(
                proof.clock, Duration.ofSeconds(30), observationLatency);
        var transfer =
            new CanonicalGameplayRegionOwnerTransferCoordinator(
                proof.sql,
                proof.clock,
                proof.transfers,
                proof.capacity(proof.sql),
                attestor.receiver(proof.transfers, proof.tags));
        var identity =
            new RuntimeIdentity(
                "game-session-service",
                "mixed-transfer-calibration",
                "localhost",
                proof.clock.instant(),
                "test",
                "test",
                "controlled-test-image");
        var original = proof.region.installation();
        try (var connection = proof.redis.connect(ByteArrayCodec.INSTANCE)) {
          assertThat(connection.sync().pexpire(ascii(original.grant.key()), 0L)).isTrue();
        }
        var leases =
            new CanonicalGameplayRegionLeaseRedisOwner(
                proof.redis, proof.coordinationUri, proof.scripts);
        long initialDeadline = transferDeadline();
        long start = System.nanoTime();
        var grant =
            leases.acquire(
                proof.scope,
                proof.prior.regionEpoch(),
                cohortSize == 3 ? Duration.ofSeconds(30) : Duration.ofMinutes(5),
                identity);
        leases.requireGrantScope(grant, proof.scope, proof.prior.regionEpoch(), identity);
        leases.verifyInitializedTimeline(grant, original.preparation);
        leases.requireCurrent(grant);
        int pages =
            (cohortSize + CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE - 1)
                / CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE;
        // Bounded verification calls may stop between pages. Keep the predecessor and original
        // receipts intact until the retained fences qualify.
        UUID verified = null;
        for (int attempt = 0; attempt < 4 * pages && verified == null; attempt++) {
          var attemptDeadline =
              OperationDeadline.start(
                  proof.clock, cohortSize == 3 ? initialDeadline : transferDeadline());
          var observationAttempt = attestor.newObservationAttempt();
          try {
            verified =
                observationAttempt.call(() ->
                    transfer.advanceWithSuccessorGrant(
                        proof.scope,
                        proof.prior,
                        attemptDeadline,
                        budget -> proof.requireCalibrationGrant(leases, grant, budget)));
          } catch (CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable expired) {
            if (cohortSize == 3) throw expired;
          } catch (
              CanonicalGameplayProtectedIncarnationReceiver.ObservationWindowExhausted exhausted) {
            // This typed failure occurs before a signed observation request can be emitted.
            // Retry only the existing bounded multi-page advance; retain the same transfer.
            if (pages <= 1) throw exhausted;
          } catch (
              CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException
                  unavailable) {
            // This exact refusal occurs before the attestor call. The receiver's
            // conservative wall cutoff can elapse before the outer deadline does.
            // Preserve the same persisted transfer and the existing bounded attempts.
            if (!mayRetryUndispatchedObservationExpiry(pages > 1, unavailable.getMessage())) {
              throw unavailable;
            }
          } catch (
              CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException rejected) {
            // A bounded advance can reach the signed observation's whole-millisecond cutoff
            // before its enclosing monotonic deadline expires. Retry only a proven expiry in
            // this attempt; the next call must obtain a fresh observation.
            boolean provenExpiry =
                attemptDeadline.isExpired() || observationAttempt.signedWindowElapsed();
            if (!mayRetryObservationRejection(pages > 1, provenExpiry, rejected.getMessage())) {
              throw rejected;
            }
          } catch (DataAccessException commitFailure) {
            // jOOQ wraps the observation guard only when it rejects the commit boundary.
            // Never retry a database error or an unknown commit outcome here.
            if (!mayRetryPagedObservationCommitRefusal(pages > 1, commitFailure)) {
              throw commitFailure;
            }
          } catch (IllegalStateException held) {
            boolean ordinaryHold =
                List.of(
                        "Normal region handoff requires complete current transfer evidence",
                        "Normal region owner transfer is held")
                    .contains(held.getMessage());
            boolean exhaustedReadback =
                attemptDeadline.remainingNanos() < Duration.ofMillis(1).toNanos()
                    && List.of(
                            "Original NEW final admission Redis readback is unavailable",
                            "No whole millisecond remains in the operation")
                        .contains(held.getMessage());
            if (cohortSize == 3 || (!ordinaryHold && !exhaustedReadback)) throw held;
          }
          assertThat(proof.currentOwner()).isEqualTo(proof.prior);
          assertThat(proof.originalImage()).isEqualTo(originalReceipts);
        }
        assertThat(verified).isEqualTo(transferId);

        int advanceObservations = attestor.observationCount();
        for (var execution : undelivered) {
          assertThat(proof.physicalExecutionState(execution)).isEqualTo("FENCED_INDETERMINATE");
        }
        assertThat(proof.physicalExecutionState(selected)).isEqualTo("COMMITTED");
        String retainedItems = proof.itemImage(transferId);
        var last = captured.getLast();
        assertThat(last.ordinal()).isEqualTo(cohortSize - 1L);
        if (loseLastMarker) proof.losePhysicalExecution(last.execution());

        leases.requireCurrent(grant);
        long deadline = cohortSize == 3 ? initialDeadline : transferDeadline();
        long installStart = System.nanoTime();
        CanonicalGameplayRegionRuntimeStatus installed = null;
        long finish;
        long finishedAt;
        int installObservations;
        if (loseLastMarker) {
          var missingKey =
              ByteBuffer.wrap(
                  proof.physicalExecutionKey(
                      last.execution(), last.assignment().tenantGameplayTag()));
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
            var failure =
                catchThrowable(() ->
                    proof.installCalibrationTransfer(
                        transfer, transferId, leases, grant, deadline));
            finish = System.nanoTime();
            finishedAt = proof.clock.millis();
            installObservations = attestor.observationCount() - advanceObservations;
            assertThat(failure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Original NEW capacity execution is indeterminate");
            // Lettuce wakes the caller just before it reports the command to listeners.
            // Keep the listener attached until its bounded notification wait completes.
            await()
                .atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(missingMarkerReads).hasValue(1));
          } finally {
            proof.redis.removeListener(readback);
          }
        } else {
          installed =
              proof.installCalibrationTransfer(transfer, transferId, leases, grant, deadline);
          finish = System.nanoTime();
          finishedAt = proof.clock.millis();
          installObservations = attestor.observationCount() - advanceObservations;
        }
        var installElapsed = Duration.ofNanos(finish - installStart);
        var totalElapsed = Duration.ofNanos(finish - start);
        LOGGER.info(
            "Mixed retained handoff calibration: items={}, lastMarkerLost={},"
                + " controlledObservationLatencyMs={}, advanceObservations={},"
                + " installObservations={}, installElapsedMs={}, totalElapsedMs={}",
            captured.size(),
            loseLastMarker,
            observationLatency.toMillis(),
            advanceObservations,
            installObservations,
            installElapsed.toMillis(),
            totalElapsed.toMillis());
        assertThat(advanceObservations).isPositive();
        assertThat(installObservations).isPositive();
        assertThat(installElapsed)
            .isGreaterThanOrEqualTo(observationLatency.multipliedBy(installObservations));
        assertThat(finishedAt).isLessThan(deadline);
        leases.requireCurrent(grant);
        assertThat(proof.itemImage(transferId)).isEqualTo(retainedItems);
        assertThat(proof.originalImage()).isEqualTo(originalReceipts);
        if (loseLastMarker) {
          assertThat(proof.currentOwner()).isEqualTo(proof.prior);
          assertThat(proof.transfers.readCurrent(transferId, last.ordinal()).controlState())
              .isEqualTo("FROZEN");
          assertThat(proof.physicalExecutionExists(last.execution())).isFalse();
          assertThatThrownBy(() ->
                  proof.installCalibrationTransfer(
                      transfer, transferId, leases, grant, transferDeadline()))
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("Original NEW capacity execution is indeterminate");
          assertThat(proof.currentOwner()).isEqualTo(proof.prior);
          assertThat(proof.itemImage(transferId)).isEqualTo(retainedItems);
          assertThat(proof.physicalExecutionExists(last.execution())).isFalse();
        } else {
          assertThat(installed).isNotNull();
          assertThat(installed.ownerInstanceId()).isEqualTo(identity.serviceInstanceId());
          assertThat(installed.leaseTokenCorrelation()).isEqualTo(grant.tokenCorrelation());
          assertThat(installed.executorFence()).isGreaterThan(proof.prior.executorFence());
          assertThat(proof.currentOwner()).isEqualTo(installed);
          assertThat(proof.transfers.readCurrent(transferId, last.ordinal()).controlState())
              .isEqualTo("COMPLETED");
        }
      }
    }
  }

  @Test
  void refusesExecutionBeyondActualConfiguredEvidenceBoundWithoutChangingRetainedCustody()
      throws Exception {
    // Leave issuer partition space for one more origin after the evidence budget is full.
    int maximumRecords = 96;
    var observeOverflow = new AtomicBoolean();
    var refusal = new AtomicReference<PSQLException>();
    var listener =
        new DefaultExecuteListener() {
          @Override
          public void exception(ExecuteContext context) {
            if (!observeOverflow.get()) {
              return;
            }
            String sql = context.sql();
            if (sql != null
                && sql.contains("INSERT INTO game_session_capacity_evidence_charge")
                && context.sqlException() instanceof PSQLException failure) {
              assertThat(refusal.compareAndSet(null, failure)).isTrue();
            }
          }
        };
    try (var proof = new TransferSqlProof(listener, maximumRecords, maximumRecords * 1_048_576L)) {
      var limits =
          proof.sql.fetchSingle(
              "SELECT maximum_records, maximum_binding_bytes, maximum_retained_records"
                  + " FROM game_session_capacity_evidence_budget WHERE tenant_id=?",
              proof.admission.candidate().bindingIdentity().tenantId());
      int bound =
          (int)
              Math.min(
                  limits.get("maximum_records", Integer.class),
                  limits.get("maximum_binding_bytes", Long.class) / 1_048_576L);
      assertThat(bound).isGreaterThan(CanonicalGameplayRegionOwnerTransferRepository.PAGE_SIZE);
      proof.seedUndeliveredDispatch(proof.execution);
      for (int index = 1; index < bound; index++) {
        proof.seedUndeliveredDispatch(proof.newIndependentControlledOriginExecution());
      }
      String originalReceipts = proof.originalImage();
      var overflow = proof.newIndependentControlledOriginExecution();
      observeOverflow.set(true);
      try {
        assertThatThrownBy(() -> proof.seedUndeliveredDispatch(overflow))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW capacity evidence budget is unavailable");
      } finally {
        observeOverflow.set(false);
      }
      var postgresFailure = refusal.get();
      assertThat((Throwable) postgresFailure).isNotNull();
      assertThat(postgresFailure.getSQLState()).isEqualTo("23514");
      var serverError = postgresFailure.getServerErrorMessage();
      assertThat(serverError).isNotNull();
      assertThat(serverError.getMessage()).isEqualTo("Capacity evidence budget is exhausted");
      assertThat(proof.executionState(overflow)).isNull();
      assertThat(proof.physicalExecutionExists(overflow)).isFalse();
      assertThat(proof.originalImage()).isEqualTo(originalReceipts);
      assertThat(proof.currentOwner()).isEqualTo(proof.prior);
      assertThat(
              proof
                  .sql
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge WHERE"
                          + " tenant_id=?",
                      proof.admission.candidate().bindingIdentity().tenantId())
                  .get(0, Long.class))
          .isEqualTo((long) bound);
      assertThat(
              proof.sql.fetchSingle(
                  "SELECT maximum_records, maximum_binding_bytes, maximum_retained_records"
                      + " FROM game_session_capacity_evidence_budget WHERE tenant_id=?",
                  proof.admission.candidate().bindingIdentity().tenantId()))
          .isEqualTo(limits);
    }
  }
}
