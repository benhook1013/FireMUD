package net.firedevops.firemud.gamesession.repository;

import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_AUTHORIZED;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_AUTHORIZED_OBSERVED;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_CLOSED;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_CLOSED_OBSERVED;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_COMMITTED_OBSERVED;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_FENCED_INDETERMINATE;
import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED;

import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.CommittedCapacityRequest;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecutionReadGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.PlayerContext;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ArgumentSpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.KeySpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.MutationEffect;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeCategory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeSpec;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendClaim;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Unregistered original-NEW execution evidence owner. Account alone owns capacity and all its
 * transitions. SQL commits the exact original identity and a single install dispatch before Redis;
 * the tenant-slot script serializes final admission against permanent same-attempt closure.
 * Missing/interrupted installation never permits replacement installation or no-commit evidence.
 */
public final class CanonicalGameplayOriginalNewCapacityExecutionOwner {
  private static final Logger LOG =
      LoggerFactory.getLogger(CanonicalGameplayOriginalNewCapacityExecutionOwner.class);
  private static final String TABLE = "game_session_original_new_capacity_execution";
  static final int MAX_IN_FLIGHT_CONNECTS = 4;
  // Shared across recreated manual owners. A non-interruptible connect occupies one of four
  // workers until it completes; saturation rejects immediately rather than retaining a queue.
  private static final java.util.concurrent.ThreadPoolExecutor CONNECTS =
      new java.util.concurrent.ThreadPoolExecutor(
          0,
          MAX_IN_FLIGHT_CONNECTS,
          30,
          TimeUnit.SECONDS,
          new java.util.concurrent.SynchronousQueue<>(),
          Thread.ofPlatform().daemon(true).name("original-new-capacity-connect-", 0).factory(),
          new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
  private final DSLContext dsl;
  private final RedisClient redis;
  private final Clock clock;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final RedisScriptCatalog scripts;
  private final CanonicalGameplayOriginalNewCapacityExecutionBudget budget;
  private final StatefulRedisConnection<byte[], byte[]> transferReadConnection;
  private final CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.TransferReceiptReader
      transferReceiptReader;

  public CanonicalGameplayOriginalNewCapacityExecutionOwner(
      DSLContext dsl,
      RedisClient redis,
      RedisScriptCatalog scripts,
      Clock clock,
      CanonicalGameplayTenantGameplayTagRepository tags) {
    this(dsl, redis, scripts, clock, tags, null, null);
  }

  private CanonicalGameplayOriginalNewCapacityExecutionOwner(
      DSLContext dsl,
      RedisClient redis,
      RedisScriptCatalog scripts,
      Clock clock,
      CanonicalGameplayTenantGameplayTagRepository tags,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      StatefulRedisConnection<byte[], byte[]> transferReadConnection) {
    this.dsl = Objects.requireNonNull(dsl);
    this.redis = Objects.requireNonNull(redis);
    this.clock = Objects.requireNonNull(clock);
    this.tags = Objects.requireNonNull(tags);
    this.scripts = Objects.requireNonNull(scripts);
    this.budget = budget;
    this.transferReadConnection = transferReadConnection;
    this.transferReceiptReader =
        transferReadConnection == null
            ? null
            : CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.retainedTransferReceiptReader(
                transferReadConnection);
  }

  void requireOrdinaryAdmission(Request request, long deadline) {
    requireOrdinaryAdmission(request, OperationDeadline.start(clock, deadline));
  }

  void requireOrdinaryAdmission(Request request, OperationDeadline deadline) {
    within(
        deadline,
        owner -> {
          CanonicalGameplayCapacityOriginRepository.requireNoRetainedOrigin(
              owner.sql(), request.admissionAttemptId());
          return null;
        });
  }

  /** Manual receiving path: persist exact custody and its physical fence before Account RPC. */
  CanonicalGameplayCapacityOrigin prepareOrigin(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      long deadline) {
    return prepareOrigin(source, request, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayCapacityOrigin prepareOrigin(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      OperationDeadline deadline) {
    noSql();
    if (budget == null)
      return within(deadline, owner -> owner.prepareOrigin(source, request, deadline));
    CurrentOwner selected = requireRequestBinding(source, request, deadline);
    var assignment = scopedTags().assignmentForTransition(source.candidate().bindingDecisionId());
    var origin =
        new CanonicalGameplayCapacityOrigin(
            request,
            source.candidate(),
            assignment.tenantGameplayTag(),
            selected.instanceId(),
            selected.fence());
    var repository = new CanonicalGameplayCapacityOriginRepository(sql());
    var preparation = repository.prepare(origin);
    var retained = preparation.retained();
    if (!retained.ownerId().equals(selected.instanceId())
        || retained.ownerFence() != selected.fence()) throw unavailable();
    if (retained.state() == CanonicalGameplayCapacityOrigin.State.OPEN) {
      if (preparation.insertedByThisCall()) {
        originRedis()
            .apply(
                origin,
                CanonicalGameplayCapacityOriginRedisOwner.Action.INIT,
                selected.instanceId(),
                selected.fence(),
                selected.instanceId(),
                selected.fence(),
                retained.state(),
                budget.deadline().withLimit(deadline).toEpochCutoff(clock));
      } else {
        originRedis()
            .readExact(origin, retained.ownerId(), retained.ownerFence(), retained.state());
      }
      // Only proven physical custody may later travel with an owner transfer.
      repository.recordPhysicalMarker(origin);
    } else if (retained.state() == CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED) {
      requireResumableOriginReplay(source, origin, retained);
    } else if (retained.state() != CanonicalGameplayCapacityOrigin.State.DENIED) {
      throw unavailable();
    }
    var after = repository.read(origin);
    if (!after.ownerId().equals(selected.instanceId())
        || after.ownerFence() != selected.fence()
        || after.state() != retained.state()) throw unavailable();
    return origin;
  }

  private void requireResumableOriginReplay(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayCapacityOrigin origin,
      CanonicalGameplayCapacityOriginRepository.Retained retained) {
    if (retained.state() != CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED
        || !origin.selectedOwnerId().equals(retained.ownerId())
        || origin.selectedOwnerFence() != retained.ownerFence()) throw unavailable();
    var execution =
        CanonicalGameplayRegionOwnerTransferRepository.decode(retained.accountResolution());
    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.requireExecutionBinding(source, execution);
    if (!Arrays.equals(
            CapacityAdmissionDigest.preimage(origin.request()),
            CapacityAdmissionDigest.preimage(execution.request()))
        || !origin.selectedOwnerId().equals(execution.selectedOwnerId())
        || origin.selectedOwnerFence() != execution.selectedOwnerFence()) throw unavailable();
    Record row = find(sql(), execution);
    if (row == null) throw unavailable();
    exact(row, execution);
    String status = row.get("status", String.class);
    if (!"AUTHORIZED".equals(status) && !"COMMITTED".equals(status)) throw unavailable();
    originRedis().readExact(origin, retained.ownerId(), retained.ownerFence(), retained.state());
    var physical = readExecution(execution, origin.tenantGameplayTag());
    String state = text(physical.get("state"));
    boolean canResumeFinal =
        "AUTHORIZED".equals(state)
            && "AUTHORIZED".equals(status)
            && source.transitionStatus()
                == CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL
            && execution.reservation().state() == State.RESERVED
            && clock.instant().isBefore(execution.reservation().expiresAt());
    if (!"COMMITTED".equals(state) && !canResumeFinal) throw unavailable();
    exactPhysicalBinding(physical, execution, state);
  }

  /**
   * Durably consumes one observation before Account lookup; lost/unknown replies cannot refund it.
   */
  public net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation.Permit
      beginOriginObservation(Request request, long deadline) {
    noSql();
    if (budget == null) {
      var permit =
          withinBackground(deadline, owner -> owner.beginOriginObservation(request, deadline));
      // Cleanup and result delivery can outlast the permit; its ordinal remains consumed.
      if (!clock.instant().isBefore(permit.deadline())) throw unavailable();
      return permit;
    }
    var repository = new CanonicalGameplayCapacityOriginRepository(sql());
    var admittedCutoff = new AtomicReference<java.time.Instant>();
    Runnable requireLiveAdmission =
        () -> {
          var cutoff = admittedCutoff.get();
          if (cutoff == null || !clock.instant().isBefore(cutoff)) throw unavailable();
        };
    var permit =
        repository.admitObservation(
            repository.readOrigin(request),
            clock,
            clock.instant(),
            java.time.Instant.ofEpochMilli(budget.absoluteDeadlineMillis()),
            budget.sqlWithCommitGuard(dsl, requireLiveAdmission),
            admittedCutoff::set);
    // Once admitted to commit, a late or uncertain reply cannot refund the ordinal.
    requireLiveAdmission.run();
    return permit;
  }

  /** Called only by the separate authenticated receiving composition, never by readExact. */
  public void receiveOriginResolution(
      net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution resolution,
      net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation.Permit
          permit,
      long deadline) {
    noSql();
    if (budget == null) {
      withinBackground(
          deadline,
          owner -> {
            owner.receiveOriginResolution(resolution, permit, deadline);
            return null;
          });
      return;
    }
    budget.check();
    var repository = new CanonicalGameplayCapacityOriginRepository(sql());
    var origin = repository.readOrigin(resolution.request());
    var before = repository.read(origin);
    boolean denied =
        resolution.status()
            == net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution.Status
                .NO_ACCEPT_RETAINED;
    var target =
        denied
            ? CanonicalGameplayCapacityOrigin.State.DENIED
            : CanonicalGameplayCapacityOrigin.State.CLOSURE_CLAIMED;
    if (permit == null) throw unavailable();
    var permitDeadline = budget.deadline().withWallLimit(clock, permit.deadline().toEpochMilli());
    var claimDeadline =
        permitDeadline.withWallLimit(
            clock, resolution.continuationPolicy().deadline().toEpochMilli());
    var claimedOrigin = new AtomicBoolean();
    var retained =
        budget
            .sqlWithCommitGuard(
                dsl,
                () -> {
                  if (claimedOrigin.get() && claimDeadline.isExpiredIncludingWallCutoff(clock))
                    throw unavailable();
                })
            .transactionResult(configuration -> {
              var tx = DSL.using(configuration);
              tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
              if (!CanonicalGameplayCapacityOriginRepository.requireObservationInTransaction(
                  tx, origin, permit, clock.instant(), resolution)) return null;
              if (resolution.status()
                  == net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution
                      .Status.UNKNOWN) return null;
              // The observation helper has acquired the custody locks. Retain any
              // policy-only adoption without starting an out-of-window claim.
              var lockedOrigin = new CanonicalGameplayCapacityOriginRepository(tx).read(origin);
              if (lockedOrigin.state() != target) {
                if (claimDeadline.isExpiredIncludingWallCutoff(clock)) return null;
                claimedOrigin.set(true);
              }
              var claimed =
                  CanonicalGameplayCapacityOriginRepository.claimInTransaction(
                      tx, origin, before.ownerId(), before.ownerFence(), target, resolution);
              if (!denied) {
                var execution =
                    new OriginalNewCapacityExecution(
                        resolution.request(),
                        resolution.reservation(),
                        origin.transitionId(),
                        origin.candidateDigest(),
                        origin.selectedOwnerId(),
                        origin.selectedOwnerFence());
                CanonicalGameplayCapacityEvidenceBudget.requireCharge(
                    tx, execution, origin.tenantGameplayTag());
                Record existing = find(tx, execution);
                if (existing == null) {
                  if (claimDeadline.isExpiredIncludingWallCutoff(clock)) {
                    if (claimedOrigin.get()) throw unavailable();
                    return null;
                  }
                  claimedOrigin.set(true);
                }
                if (existing != null) {
                  exact(existing, execution);
                  if (!"CLOSURE_CLAIMED".equals(existing.get("status", String.class))
                      && !"CLOSED".equals(existing.get("status", String.class)))
                    throw unavailable();
                } else if (tx.execute(
                        "INSERT INTO "
                            + TABLE
                            + " (tenant_id,request_id,admission_id,admission_attempt_id,transition_id,capacity_rearm_fence,reservation_id,reservation_fence,mutation_digest,execution_digest,canonical_execution,selected_owner_id,selected_owner_fence,tenant_gameplay_tag,status)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'CLOSURE_CLAIMED')",
                        resolution.request().identity().tenantId(),
                        resolution.request().identity().requestId(),
                        resolution.request().identity().admissionId(),
                        resolution.request().admissionAttemptId(),
                        origin.transitionId(),
                        resolution.request().capacityRearmFence(),
                        resolution.reservation().reservationId(),
                        resolution.reservation().reservationFence(),
                        resolution.request().mutationDigest(),
                        execution.digest(),
                        execution.canonicalBytes(),
                        origin.selectedOwnerId(),
                        origin.selectedOwnerFence(),
                        origin.tenantGameplayTag())
                    != 1) throw unavailable();
              }
              return claimed;
            });
    if (retained == null) throw unavailable();
    long physicalDeadline =
        Math.min(
            budget.absoluteDeadlineMillis(),
            Math.min(
                permit.deadline().toEpochMilli(),
                resolution.continuationPolicy().deadline().toEpochMilli()));
    if (clock.millis() >= physicalDeadline) throw unavailable();
    originRedis()
        .apply(
            origin,
            denied
                ? CanonicalGameplayCapacityOriginRedisOwner.Action.DENY
                : CanonicalGameplayCapacityOriginRedisOwner.Action.CLOSE_CUSTODY,
            retained.ownerId(),
            retained.ownerFence(),
            retained.ownerId(),
            retained.ownerFence(),
            retained.state(),
            physicalDeadline);
    if (denied) {
      // Exact origin retirement is retained above. This callback does not carry the typed
      // Account refusal required to settle its separate execution charge.
      return;
    }
    var execution =
        new OriginalNewCapacityExecution(
            resolution.request(),
            resolution.reservation(),
            origin.transitionId(),
            origin.candidateDigest(),
            origin.selectedOwnerId(),
            origin.selectedOwnerFence());
    Record transition = transition(execution);
    var assignment =
        "ABORTED".equals(transition.get("status", String.class))
            ? scopedTags().assignmentForRetainedCapacityExecution(origin.transitionId())
            : scopedTags().assignmentForTransition(origin.transitionId());
    long result =
        scopedFinalOwner()
            .forOrigin(origin, retained)
            .closeCapacityExecutionOnce(
                execution, origin.candidate(), assignment, physicalDeadline);
    if (result != CAPACITY_EXECUTION_CLOSED && result != CAPACITY_EXECUTION_CLOSED_OBSERVED)
      throw unavailable();
    retainOriginClosed(origin, retained, execution, assignment, result);
  }

  /**
   * Retains the closure proof under the origin's current custody, which a completed owner transfer
   * may have moved to the successor. The ordinary path stays bound to the selected owner; this one
   * requires the custody holder to be the current unpaused, unfrozen region owner in the same
   * transaction as the durable CLOSED write. The execution's immutable identity, charge, physical
   * CLOSED binding and terminal state machine are unchanged.
   */
  private void retainOriginClosed(
      CanonicalGameplayCapacityOrigin origin,
      CanonicalGameplayCapacityOriginRepository.Retained custody,
      OriginalNewCapacityExecution execution,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      long result) {
    Record row = find(sql(), execution);
    if (row == null) throw unavailable();
    exact(row, execution);
    Record transition = transition(execution);
    if ("COMMITTED".equals(transition.get("status", String.class))) {
      retainCommittedBeforeCleanup(execution.request(), execution.reservation(), budget.deadline());
      throw unavailable();
    }
    if ("CLOSED".equals(row.get("status", String.class))) {
      Snapshot proof = readExact(execution.request(), execution.reservation(), false);
      if (!"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(proof.disposition())) throw unavailable();
      return;
    }
    requireClosureSource(execution, transition);
    if (!assignment.tenantGameplayTag().equals(row.get("tenant_gameplay_tag", String.class)))
      throw unavailable();
    Map<String, byte[]> physical = readExecution(execution, assignment.tenantGameplayTag());
    exactPhysicalBinding(physical, execution, "CLOSED");
    try {
      requireCandidateAndIndexes(row, origin.candidate(), null, execution, assignment);
    } catch (IllegalStateException servingProofUnavailable) {
      if (result != CAPACITY_EXECUTION_CLOSED_OBSERVED) throw servingProofUnavailable;
      Snapshot retained = readExact(execution.request(), execution.reservation(), false);
      if (!"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(retained.disposition()))
        throw servingProofUnavailable;
      return;
    }
    byte[] proof =
        execution.terminalEvidence(
            "NOT_EXECUTED_AFTER_AUTHORIZATION",
            execution.candidateDigest(),
            closedReceipt(execution));
    sql()
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          // Authorize the durable write itself: the custody holder must still be the current
          // unpaused, unfrozen region owner when CLOSED commits.
          CanonicalGameplayCapacityOriginRepository.requireCurrentCustody(tx, origin, custody);
          var current =
              lockSelectedOwner(
                  tx,
                  origin.candidate(),
                  new CurrentOwner(custody.ownerId(), custody.ownerFence()));
          if (!Boolean.FALSE.equals(current.get("paused", Boolean.class))) throw unavailable();
          CanonicalGameplayCapacityEvidenceBudget.requireCharge(
              tx, execution, assignment.tenantGameplayTag());
          retainTerminal(tx, execution, "CLOSED", proof);
        });
  }

  CanonicalGameplayCapacityOriginRedisOwner.Readback transferOriginCustody(
      CanonicalGameplayCapacityOriginTransferRepository.Item item, long deadline) {
    if (budget == null)
      return within(deadline, owner -> owner.transferOriginCustody(item, deadline));
    budget.check();
    return originRedis()
        .apply(
            item.origin(),
            CanonicalGameplayCapacityOriginRedisOwner.Action.TRANSFER,
            item.oldOwner(),
            item.oldFence(),
            item.newOwner(),
            item.newFence(),
            item.state(),
            Math.min(deadline, budget.absoluteDeadlineMillis()));
  }

  CanonicalGameplayCapacityOriginRedisOwner.Readback readOriginTransferCustody(
      CanonicalGameplayCapacityOriginTransferRepository.Item item, long deadline) {
    if (budget == null)
      return within(deadline, owner -> owner.readOriginTransferCustody(item, deadline));
    budget.check();
    if (transferReadConnection != null) {
      return originRedis()
          .readExact(
              transferReadConnection.async(),
              item.origin(),
              item.newOwner(),
              item.newFence(),
              item.state());
    }
    return originRedis().readExact(item.origin(), item.newOwner(), item.newFence(), item.state());
  }

  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner bindFinalOwnerToOrigin(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner finalOwner,
      CanonicalGameplayCapacityOrigin origin,
      long deadline) {
    return bindFinalOwnerToOrigin(finalOwner, origin, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner bindFinalOwnerToOrigin(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner finalOwner,
      CanonicalGameplayCapacityOrigin origin,
      OperationDeadline deadline) {
    if (budget == null)
      return within(deadline, owner -> owner.bindFinalOwnerToOrigin(finalOwner, origin, deadline));
    budget.check();
    return finalOwner.forOrigin(
        origin, new CanonicalGameplayCapacityOriginRepository(sql()).read(origin));
  }

  private CanonicalGameplayCapacityOriginRedisOwner originRedis() {
    var descriptor = scripts.require("game-session.original-new-capacity-origin-custody.v2");
    var expectedArguments =
        java.util.List.of(
                "action",
                "originDigest",
                "oldOwner",
                "oldFence",
                "newOwner",
                "newFence",
                "capturedState",
                "absoluteDeadlineMillis")
            .stream()
            .map(
                net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ArgumentSpec
                    ::new)
            .toList();
    if (!"game-session.original-new-capacity-origin-custody.v2".equals(descriptor.scriptId())
        || !"redis/lua/game-session-original-new-capacity-origin-custody.lua"
            .equals(descriptor.resourcePath())
        || !"game-session-service".equals(descriptor.owner())
        || !"gamesession_coord_app".equals(descriptor.principal())
        || descriptor.role()
            != net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.RedisRole
                .COORDINATION
        || !descriptor.arguments().equals(expectedArguments)
        || !descriptor
            .keys()
            .equals(
                java.util.List.of(
                    new net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.KeySpec(
                        "capacityOrigin",
                        "session:game:capacity-origin:",
                        net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor
                            .HashTagDeclaration.REQUIRED)))) throw unavailable();
    try (var input =
        CanonicalGameplayOriginalNewCapacityExecutionOwner.class
            .getClassLoader()
            .getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) throw unavailable();
      byte[] script = input.readAllBytes();
      return new CanonicalGameplayCapacityOriginRedisOwner(
          this::connectForRead,
          budget::remainingMillis,
          budget::awaitAsyncClose,
          script,
          descriptor.sha256());
    } catch (java.io.IOException invalid) {
      throw unavailable();
    }
  }

  OriginalNewCapacityExecution bind(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      Result result) {
    return bind(source, request, result, Long.MAX_VALUE);
  }

  OriginalNewCapacityExecution bind(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      Result result,
      long deadline) {
    return bind(source, request, result, deadline, null);
  }

  OriginalNewCapacityExecution bind(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      Result result,
      long deadline,
      CurrentOwner expectedOwner) {
    return bind(source, request, result, OperationDeadline.start(clock, deadline), expectedOwner);
  }

  OriginalNewCapacityExecution bind(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      Result result,
      OperationDeadline deadline,
      CurrentOwner expectedOwner) {
    if (budget == null)
      return within(
          deadline, owner -> owner.bind(source, request, result, deadline, expectedOwner));
    budget.check();
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    result.requireBinding(request);
    CurrentOwner selected = requireRequestBinding(source, request, deadline);
    if (expectedOwner != null && !expectedOwner.equals(selected)) throw unavailable();
    var candidate = source.candidate();
    return new OriginalNewCapacityExecution(
        request,
        result,
        candidate.bindingDecisionId(),
        source.candidateDigest(),
        selected.instanceId(),
        selected.fence());
  }

  /** Qualifies deterministic candidate binding before Account commits a reservation. */
  CurrentOwner requireRequestBinding(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      long deadline) {
    return requireRequestBinding(source, request, OperationDeadline.start(clock, deadline));
  }

  CurrentOwner requireRequestBinding(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      OperationDeadline deadline) {
    noSql();
    if (budget == null)
      return within(deadline, owner -> owner.requireRequestBinding(source, request, deadline));
    budget.check();
    requireExactRequest(source.candidate(), request);
    if (!request
        .targetNamespace()
        .equals(source.regionAcknowledgement().entityWorkloadNamespace())) {
      throw unavailable();
    }
    CurrentOwner selected = currentOwner(source.candidate());
    if (selected.fence() != source.regionAcknowledgement().executorFence().longValueExact())
      throw unavailable();
    return selected;
  }

  CurrentOwner requireRequestBinding(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      long deadline,
      Deadline admissionDeadline) {
    return requireRequestBinding(
        source, request, OperationDeadline.start(clock, deadline).withLimit(admissionDeadline));
  }

  private static void requireExactRequest(
      CanonicalGameplayOriginalNewCandidate candidate, Request request) {
    // Account owns fresh policy denial; coherent non-creating evidence must reach that owner.
    request.requireStructurallyValid();
    var binding = candidate.bindingIdentity();
    var target = candidate.targetEvidence();
    if (!(request.context() instanceof PlayerContext player)
        || !"SHARED".equals(target.playableStateScope())
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || !target.targetNamespace().equals(request.targetNamespace())
        || !binding.accountId().equals(player.accountId())
        || !binding.tenantId().equals(player.tenantId())
        || !binding.playableStateNamespaceId().equals(player.playableStateNamespaceId())
        || !binding.gameInstanceId().equals(player.gameInstanceId())
        || !binding.characterId().equals(player.characterId())
        || !binding.sessionId().equals(player.sessionId().toString())
        || !target.realmId().equals(player.realmId())
        || !(request.evidence().fields().get("target") instanceof Map<?, ?> evidenceTarget)
        || !Long.toString(target.catalogRevision()).equals(evidenceTarget.get("catalogRevision"))
        || !Long.toString(target.pointerVersion()).equals(evidenceTarget.get("pointerVersion"))
        || !Long.toString(target.activeWorldEpoch()).equals(evidenceTarget.get("activeWorldEpoch"))
        || !target.canonicalVersionId().toString().equals(evidenceTarget.get("canonicalVersionId"))
        || !player
            .requestId()
            .toString()
            .equals(candidate.leaseEvidence().carrier().get("requestId"))
        || !request.identity().admissionId().equals(candidate.bindingDecisionId())
        || !Objects.equals(
            request.evidence().fields().get("authorityTuple"),
            candidate.leaseEvidence().carrier().get("authorityTuple"))) throw unavailable();
  }

  /** The retained abort only replays the denial its original owner settled before abort. */
  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge reconcileAbortedDenial(
      CanonicalGameplayAdmissionDecision decision,
      Request request,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      long deadline) {
    return reconcileAbortedDenial(
        decision, request, installation, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge reconcileAbortedDenial(
      CanonicalGameplayAdmissionDecision decision,
      Request request,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      OperationDeadline deadline) {
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    var installed = installation.status;
    var identity = decision.candidate();
    if (!decision.bindingDecisionId().equals(installation.transitionId)
        || !identity.tenantId().equals(installed.tenantId())
        || !identity.gameInstanceId().equals(installed.gameInstanceId())
        || !identity.regionId().equals(installed.regionId())
        || identity.regionEpoch().longValueExact() != installed.regionEpoch()) {
      throw unavailable();
    }
    return within(
        deadline,
        owner ->
            owner
                .sql()
                .transactionResult(configuration -> {
                  var tx = DSL.using(configuration);
                  tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                  var selected =
                      new CurrentOwner(
                          installed.ownerInstanceId(), installed.executorFence().longValueExact());
                  tx.fetch(
                      "SELECT require_gs_capacity_send_owner(?,?,?,?)",
                      identity.tenantId(),
                      decision.bindingDecisionId(),
                      selected.instanceId(),
                      selected.fence());
                  var source =
                      CanonicalGameplayBindingInventoryRepository
                          .lockOriginalNewAbortedDenialSource(tx, decision);
                  if (source == null) return null;

                  requireExactRequest(source.candidate(), request);
                  var original = source.regionAcknowledgement();
                  long originalFence = original.executorFence().longValueExact();
                  if (selected.fence() < originalFence) throw unavailable();
                  var assignment =
                      owner
                          .scopedTags()
                          .readAssignmentForRetainedCapacityExecution(
                              tx, decision.bindingDecisionId(), original.entityWorkloadNamespace());
                  if (selected.fence() == originalFence) {
                    if (!original
                        .leaseTokenCorrelation()
                        .equals(installed.leaseTokenCorrelation())) {
                      throw unavailable();
                    }
                    CanonicalGameplayBindingInventoryRepository.requireCurrentRegionOwner(
                        tx, installed, false);
                  }
                  return CanonicalGameplayCapacityEvidenceBudget.readRetainedDenial(
                      tx,
                      request,
                      source.candidateDigest(),
                      assignment.tenantGameplayTag(),
                      originalFence);
                }));
  }

  /** Checks the caller's complete original request against the execution linked by the receipt. */
  CommittedCapacitySource requireCommittedRequest(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      long deadline) {
    return requireCommittedRequest(source, request, OperationDeadline.start(clock, deadline));
  }

  CommittedCapacitySource requireCommittedRequest(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      OperationDeadline deadline) {
    if (budget == null) {
      return within(deadline, owner -> owner.requireCommittedRequest(source, request, deadline));
    }
    budget.check();
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    var identity = request.identity();
    var row =
        sql()
            .fetchOne(
                "SELECT e.canonical_execution, e.execution_digest, e.reservation_id, e.reservation_fence,"
                    + " convert_from(e.canonical_execution, 'UTF8')::jsonb ->> 'canonicalAttemptPayload' AS attempt_payload,"
                    + " convert_from(e.canonical_execution, 'UTF8')::jsonb ->> 'reservationId' AS bound_reservation_id,"
                    + " convert_from(e.canonical_execution, 'UTF8')::jsonb ->> 'reservationFence' AS bound_reservation_fence"
                    + " FROM "
                    + TABLE
                    + " e JOIN game_session_canonical_binding_transition t"
                    + " ON t.transition_id=e.transition_id"
                    + " AND t.original_new_capacity_execution_digest=e.execution_digest"
                    + " WHERE t.status='COMMITTED' AND e.status IN ('AUTHORIZED','COMMITTED')"
                    + " AND e.tenant_id=? AND e.request_id=?"
                    + " AND e.admission_id=? AND e.admission_attempt_id=?"
                    + " AND e.transition_id=? AND t.original_new_candidate_digest=?",
                identity.tenantId(),
                identity.requestId(),
                identity.admissionId(),
                request.admissionAttemptId(),
                source.candidate().bindingDecisionId(),
                source.candidateDigest());
    if (row == null) throw unavailable();
    byte[] canonical = row.get("canonical_execution", byte[].class);
    String requestPayload =
        java.util.Base64.getEncoder()
            .encodeToString(
                net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(
                    request));
    UUID reservationId = row.get("reservation_id", UUID.class);
    Long reservationFence = row.get("reservation_fence", Long.class);
    String executionDigest = row.get("execution_digest", String.class);
    if (canonical == null
        || !("sha256:" + OriginalNewCapacityExecution.sha256(canonical)).equals(executionDigest)
        || !requestPayload.equals(row.get("attempt_payload", String.class))
        || reservationId == null
        || !reservationId.toString().equals(row.get("bound_reservation_id", String.class))
        || reservationFence == null
        || !reservationFence.toString().equals(row.get("bound_reservation_fence", String.class))) {
      throw unavailable();
    }
    return new CommittedCapacitySource(
        new CommittedCapacityRequest(request, reservationId, reservationFence), executionDigest);
  }

  record CommittedCapacitySource(CommittedCapacityRequest selector, String executionDigest) {}

  /** Returns the retained charge on exact replay, or null for a newly committed charge. */
  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge precharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      long deadline) {
    return precharge(source, request, selected, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge precharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline) {
    if (budget == null)
      return within(deadline, owner -> owner.precharge(source, request, selected, deadline));
    budget.check();
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    if (!source.candidate().bindingDecisionId().equals(request.identity().admissionId())
        || !source.candidate().bindingIdentity().tenantId().equals(request.identity().tenantId())
        || selected.fence() != source.regionAcknowledgement().executorFence().longValueExact()) {
      throw unavailable();
    }
    var candidate = source.candidate();
    var assignment = scopedTags().assignmentForTransition(candidate.bindingDecisionId());
    return sql()
        .transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          requireSelectedOwner(tx, candidate, selected);
          // Region -> transition -> budget: hold the PROVISIONAL transition so a concurrent
          // Account abort either sees this charge or commits first and refuses it.
          requireProvisionalTransitionForCapacity(tx, candidate.bindingDecisionId());
          return CanonicalGameplayCapacityEvidenceBudget.precharge(
              tx,
              request,
              source.candidateDigest(),
              selected,
              assignment.tenantGameplayTag(),
              clock);
        });
  }

  SendDisposition authorizeAccountSend(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      long deadline) {
    var claim = claimAccountSend(source, request, selected, deadline, null);
    if (claim.disposition() == SendDisposition.AUTHORIZE_NEW) claim.finish().accept(true);
    return claim.disposition();
  }

  SendClaim claimAccountSend(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      long deadline,
      Deadline rpcDeadline) {
    return authorizeAccountSendOwned(
        source, request, selected, OperationDeadline.start(clock, deadline).withLimit(rpcDeadline));
  }

  SendClaim authorizeAccountSendOwned(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline) {
    return authorizeAccountSendOwned(source, request, selected, deadline, null);
  }

  SendClaim authorizeAccountSendOwned(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline,
      CanonicalGameplayCapacityOrigin origin) {
    noSql();
    var finish = new AtomicReference<Consumer<Boolean>>(ignored -> {});
    var acknowledged = new AtomicReference<CanonicalGameplayCapacityEvidenceBudget.SendDecision>();
    var decision =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithAbandonedSettlement(
            clock,
            deadline,
            scoped ->
                new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                        dsl, redis, scripts, clock, tags, scoped, null)
                    .retainAccountSendClaim(source, request, selected, origin, acknowledged::set),
            result -> result != null && result.disposition() == SendDisposition.AUTHORIZE_NEW,
            acknowledged::get,
            (settlement, abandoned) -> {
              var owner =
                  new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                      dsl, redis, scripts, clock, tags, settlement, null);
              while (true) {
                try {
                  owner.retainSkippedSend(source, request, selected, settlement.deadline());
                  break;
                } catch (DataAccessException failure) {
                  // Replay only the exact local CAS within the inherited permit and deadline.
                  try {
                    TimeUnit.NANOSECONDS.sleep(
                        Math.min(settlement.remainingNanos(), TimeUnit.MILLISECONDS.toNanos(25)));
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failure.addSuppressed(interrupted);
                    throw failure;
                  }
                }
              }
            },
            finish::set);
    return new SendClaim(decision.disposition(), finish.get(), decision.retainedDenial());
  }

  private CanonicalGameplayCapacityEvidenceBudget.SendDecision retainAccountSendClaim(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      CanonicalGameplayCapacityOrigin origin,
      Consumer<CanonicalGameplayCapacityEvidenceBudget.SendDecision> acknowledge) {
    budget.check();
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    var candidate = source.candidate();
    var prepared = new AtomicReference<CanonicalGameplayCapacityEvidenceBudget.SendDecision>();
    return budget
        .sqlWithCommitAcknowledgement(dsl, () -> acknowledge.accept(prepared.get()))
        .transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          // The send-state trigger requires READ COMMITTED; never inherit a stricter default.
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          if (origin != null) CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
          requireSelectedOwner(tx, candidate, selected);
          requireProvisionalTransitionForCapacity(tx, candidate.bindingDecisionId());
          if (origin == null) {
            CanonicalGameplayCapacityOriginRepository.requireNoRetainedOrigin(
                tx, request.admissionAttemptId());
          } else {
            if (!Arrays.equals(
                    CapacityAdmissionDigest.preimage(origin.request()),
                    CapacityAdmissionDigest.preimage(request))
                || !candidate.bindingDecisionId().equals(origin.transitionId())
                || !source.candidateDigest().equals(origin.candidateDigest())) throw unavailable();
            var retained = new CanonicalGameplayCapacityOriginRepository(tx).read(origin);
            if (!selected.instanceId().equals(retained.ownerId())
                || selected.fence() != retained.ownerFence()) throw unavailable();
            if (retained.state() == CanonicalGameplayCapacityOrigin.State.DENIED
                || retained.state() == CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED) {
              // A terminal origin or a previously dispatched exact origin may only read.
              var readOnly =
                  new CanonicalGameplayCapacityEvidenceBudget.SendDecision(
                      SendDisposition.READ_RETAINED);
              prepared.set(readOnly);
              return readOnly;
            }
            if (retained.state() != CanonicalGameplayCapacityOrigin.State.OPEN) throw unavailable();
          }
          var assignment =
              scopedTags()
                  .readAssignmentForRetainedCapacityExecution(tx, candidate.bindingDecisionId());
          var disposition =
              CanonicalGameplayCapacityEvidenceBudget.authorizeAccountSend(
                  tx, request, source.candidateDigest(), selected, assignment.tenantGameplayTag());
          prepared.set(disposition);
          return disposition;
        });
  }

  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge findExistingCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      long deadline) {
    return findExistingCharge(source, request, selected, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayCapacityEvidenceBudget.RetainedCharge findExistingCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline) {
    return within(
        deadline,
        owner -> {
          var candidate = source.candidate();
          return owner
              .sql()
              .transactionResult(configuration -> {
                var tx = DSL.using(configuration);
                requireSelectedOwner(tx, candidate, selected);
                if (tx.fetchOne(
                        "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                        request.admissionAttemptId())
                    == null) return null;
                var assignment =
                    owner
                        .scopedTags()
                        .readAssignmentForRetainedCapacityExecution(
                            tx, candidate.bindingDecisionId());
                return CanonicalGameplayCapacityEvidenceBudget.findExistingCharge(
                    tx,
                    request,
                    source.candidateDigest(),
                    selected,
                    assignment.tenantGameplayTag());
              });
        });
  }

  void requireClaimedDenialSource(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      long deadline,
      Deadline admissionDeadline) {
    requireClaimedDenialSource(
        source,
        request,
        selected,
        OperationDeadline.start(clock, deadline).withLimit(admissionDeadline));
  }

  void requireClaimedDenialSource(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline) {
    withDenialCharge(
        source,
        request,
        selected,
        deadline,
        (tx, tag) ->
            CanonicalGameplayCapacityEvidenceBudget.requireClaimedDenialSource(
                tx, request, source.candidateDigest(), selected, tag));
  }

  void settleClaimedDeniedCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      Refusal denial,
      long deadline,
      Deadline admissionDeadline) {
    settleClaimedDeniedCharge(
        source,
        request,
        selected,
        denial,
        OperationDeadline.start(clock, deadline).withLimit(admissionDeadline));
  }

  void settleClaimedDeniedCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      Refusal denial,
      OperationDeadline deadline) {
    withDenialCharge(
        source,
        request,
        selected,
        deadline,
        (tx, tag) -> {
          CanonicalGameplayCapacityEvidenceBudget.requireClaimedDenialSource(
              tx, request, source.candidateDigest(), selected, tag);
          CanonicalGameplayCapacityEvidenceBudget.settleDenied(
              tx, request, source.candidateDigest(), selected, tag, denial);
        });
  }

  void retireQuotaDeniedOrigin(
      CanonicalGameplayCapacityOrigin origin, Refusal denial, OperationDeadline deadline) {
    within(
        deadline,
        owner -> {
          var resolution =
              new AccountCapacityOriginResolution(
                  origin.request(),
                  AccountCapacityOriginResolution.Status.NO_ACCEPT_RETAINED,
                  null,
                  denial.durableDenialId());
          var repository = new CanonicalGameplayCapacityOriginRepository(owner.sql());
          var before = repository.read(origin);
          if (!origin.selectedOwnerId().equals(before.ownerId())
              || origin.selectedOwnerFence() != before.ownerFence()) throw unavailable();
          var retained =
              owner
                  .sql()
                  .transactionResult(configuration ->
                      CanonicalGameplayCapacityOriginRepository.claimInTransaction(
                          DSL.using(configuration),
                          origin,
                          before.ownerId(),
                          before.ownerFence(),
                          CanonicalGameplayCapacityOrigin.State.DENIED,
                          resolution));
          owner
              .originRedis()
              .apply(
                  origin,
                  CanonicalGameplayCapacityOriginRedisOwner.Action.DENY,
                  retained.ownerId(),
                  retained.ownerFence(),
                  retained.ownerId(),
                  retained.ownerFence(),
                  retained.state(),
                  owner.budget.absoluteDeadlineMillis());
          owner
              .sql()
              .transaction(configuration -> {
                var tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                var selected =
                    new CurrentOwner(origin.selectedOwnerId(), origin.selectedOwnerFence());
                requireSelectedOwner(tx, origin.candidate(), selected);
                CanonicalGameplayCapacityEvidenceBudget.settleDenied(
                    tx,
                    origin.request(),
                    origin.candidateDigest(),
                    selected,
                    origin.tenantGameplayTag(),
                    denial);
              });
          return null;
        });
  }

  void settleDeniedCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      Refusal denial,
      long deadline) {
    settleDeniedCharge(source, request, selected, denial, OperationDeadline.start(clock, deadline));
  }

  void settleDeniedCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      Refusal denial,
      OperationDeadline deadline) {
    withDenialCharge(
        source,
        request,
        selected,
        deadline,
        (tx, tag) ->
            CanonicalGameplayCapacityEvidenceBudget.settleDenied(
                tx, request, source.candidateDigest(), selected, tag, denial));
  }

  private void withDenialCharge(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline,
      java.util.function.BiConsumer<DSLContext, String> operation) {
    within(
        deadline,
        owner -> {
          var candidate = source.candidate();
          // A charged attempt already owns its mapping. An exact durable Account abort may
          // precede a retry of denial settlement, but cannot confer new admission authority.
          var assignment =
              owner
                  .scopedTags()
                  .readAssignmentForRetainedCapacityExecution(request.identity().admissionId());
          owner
              .sql()
              .transaction(configuration -> {
                var tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                requireSelectedOwner(tx, candidate, selected);
                operation.accept(tx, assignment.tenantGameplayTag());
              });
          return null;
        });
  }

  private void retainSkippedSend(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      Request request,
      CurrentOwner selected,
      OperationDeadline deadline) {
    within(
        deadline,
        owner -> {
          var candidate = source.candidate();
          owner
              .sql()
              .transaction(configuration -> {
                var tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                requireSelectedOwner(tx, candidate, selected, true);
                requireProvisionalTransitionForCapacity(tx, candidate.bindingDecisionId());
                var assignment =
                    owner
                        .scopedTags()
                        .readAssignmentForRetainedCapacityExecution(
                            tx, candidate.bindingDecisionId());
                CanonicalGameplayCapacityEvidenceBudget.settleSkippedSend(
                    tx,
                    request,
                    source.candidateDigest(),
                    selected,
                    assignment.tenantGameplayTag());
              });
          return null;
        });
  }

  /** Returns only after independently reading the already-installed exact execution record. */
  void authorize(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      long deadline) {
    authorize(
        source,
        template,
        accountOpen,
        issuerOpen,
        execution,
        OperationDeadline.start(clock, deadline));
  }

  void authorize(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      OperationDeadline deadline) {
    authorizeWithOrigin(source, template, accountOpen, issuerOpen, execution, deadline, null);
  }

  void authorizeWithOrigin(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      OperationDeadline deadline,
      CanonicalGameplayCapacityOrigin origin) {
    noSql();
    if (budget == null) {
      if (template == null) throw unavailable();
      var privateTemplate = template.copyForBoundedFinal();
      var templateClaimed = new java.util.concurrent.atomic.AtomicBoolean();
      try {
        within(
            deadline,
            owner -> {
              if (!templateClaimed.compareAndSet(false, true)) throw unavailable();
              try (privateTemplate) {
                owner.authorizeWithOrigin(
                    source, privateTemplate, accountOpen, issuerOpen, execution, deadline, origin);
                return null;
              }
            });
      } finally {
        // A caller that returned before worker admission still owns the unused copy.
        if (templateClaimed.compareAndSet(false, true)) privateTemplate.close();
      }
      return;
    }
    budget.check();
    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.requireExecutionBinding(source, execution);
    var assignment = scopedTags().assignmentForTransition(execution.transitionId());
    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.PreparedCapacityInstall install = null;
    Record retained = find(sql(), execution);
    if (retained != null) {
      // Preserve exact retry/recovery behavior: an existing dispatch never needs fresh inputs.
      exact(retained, execution);
    } else {
      try {
        var finalOwner = scopedFinalOwner();
        if (origin != null) {
          // Prepare without dispatching. SQL below must still claim the exact origin and
          // execution atomically before this handle can submit anything.
          var retainedOrigin = new CanonicalGameplayCapacityOriginRepository(sql()).read(origin);
          if (retainedOrigin.state() != CanonicalGameplayCapacityOrigin.State.OPEN
              || !execution.selectedOwnerId().equals(retainedOrigin.ownerId())
              || execution.selectedOwnerFence() != retainedOrigin.ownerFence()) throw unavailable();
          finalOwner =
              finalOwner.forOrigin(
                  origin,
                  new CanonicalGameplayCapacityOriginRepository.Retained(
                      CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED,
                      retainedOrigin.ownerId(),
                      retainedOrigin.ownerFence(),
                      execution.canonicalBytes()));
        }
        install =
            finalOwner.prepareCapacityInstall(
                source,
                template,
                accountOpen,
                issuerOpen,
                execution,
                budget.deadline().withLimit(deadline));
      } catch (RuntimeException preparationFailure) {
        // Only an exact concurrent dispatcher can turn a preflight failure into read-only recovery.
        Record concurrentlyRetained = find(sql(), execution);
        if (concurrentlyRetained == null) throw preparationFailure;
        exact(concurrentlyRetained, execution);
      }
    }
    try (var prepared = install) {
      var insertedDispatch = new AtomicBoolean();
      boolean dispatch =
          budget
              .sqlWithCommitGuard(
                  dsl,
                  () -> {
                    if (insertedDispatch.get()) requireInstallDispatchReady(prepared, execution);
                  })
              .transactionResult(configuration -> {
                var tx = DSL.using(configuration);
                tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
                // Serialize original effect custody with every durable region-owner replacement.
                // This lock is released before any Redis command is submitted.
                if (origin != null)
                  CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
                requireSelectedOwner(
                    tx,
                    source.candidate(),
                    new CurrentOwner(execution.selectedOwnerId(), execution.selectedOwnerFence()));
                if (origin == null) {
                  CanonicalGameplayCapacityOriginRepository.requireNoRetainedOrigin(
                      tx, execution.request().admissionAttemptId());
                } else {
                  CanonicalGameplayCapacityOriginRepository.claimDispatchInTransaction(
                      tx, origin, execution);
                }
                Record row = find(tx, execution);
                if (row != null) {
                  exact(row, execution);
                  if (!"COMMITTED".equals(row.get("status", String.class))) {
                    CanonicalGameplayCapacityEvidenceBudget.requireCharge(
                        tx, execution, assignment.tenantGameplayTag());
                  }
                  return false;
                }
                if (prepared == null
                    || execution.reservation().state() != State.RESERVED
                    || !clock.instant().isBefore(execution.reservation().expiresAt()))
                  throw unavailable();
                // Lock the original transition to exclude preparing an unrelated successor
                // binding.
                Record transition =
                    tx.fetchOne(
                        "SELECT * FROM game_session_canonical_binding_transition WHERE transition_id = ? FOR UPDATE",
                        execution.transitionId());
                if (transition == null
                    || !"PROVISIONAL".equals(transition.get("status", String.class))
                    || !Arrays.equals(
                        source.candidate().canonicalBytes(),
                        transition.get("original_new_candidate_bytes", byte[].class)))
                  throw unavailable();
                prepared.requireReady();
                int inserted =
                    tx.execute(
                        "INSERT INTO "
                            + TABLE
                            + " (tenant_id, request_id, admission_id, admission_attempt_id, transition_id, capacity_rearm_fence, reservation_id, reservation_fence, mutation_digest, execution_digest, canonical_execution, selected_owner_id, selected_owner_fence, tenant_gameplay_tag, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'INSTALL_DISPATCHED')",
                        execution.request().identity().tenantId(),
                        execution.request().identity().requestId(),
                        execution.request().identity().admissionId(),
                        execution.request().admissionAttemptId(),
                        execution.transitionId(),
                        execution.request().capacityRearmFence(),
                        execution.reservation().reservationId(),
                        execution.reservation().reservationFence(),
                        execution.request().mutationDigest(),
                        execution.digest(),
                        execution.canonicalBytes(),
                        execution.selectedOwnerId(),
                        execution.selectedOwnerFence(),
                        assignment.tenantGameplayTag());
                if (inserted != 1) throw unavailable();
                // Recheck at JDBC commit admission. The insert and any later transaction
                // callbacks may consume the remaining dispatch window.
                insertedDispatch.set(true);
                return true;
              });
      // A lost SQL commit reply intentionally loses dispatch permission; retries only inspect.
      if (!dispatch && origin != null) {
        requireResumableOriginReplay(
            source, origin, new CanonicalGameplayCapacityOriginRepository(sql()).read(origin));
        return;
      }
      if (dispatch) {
        if (origin != null)
          originRedis()
              .apply(
                  origin,
                  CanonicalGameplayCapacityOriginRedisOwner.Action.DISPATCH,
                  execution.selectedOwnerId(),
                  execution.selectedOwnerFence(),
                  execution.selectedOwnerId(),
                  execution.selectedOwnerFence(),
                  CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED,
                  budget.deadline().withLimit(deadline).toEpochCutoff(clock));
        long result = prepared.dispatch();
        if (result != CAPACITY_EXECUTION_AUTHORIZED
            && result != CAPACITY_EXECUTION_AUTHORIZED_OBSERVED
            && result != CAPACITY_EXECUTION_COMMITTED_OBSERVED) throw unavailable();
      }
    }
    Map<String, byte[]> physical = readExecution(execution, assignment.tenantGameplayTag());
    String state = text(physical.get("state"));
    if (!"AUTHORIZED".equals(state) && !"COMMITTED".equals(state)) throw unavailable();
    exactPhysicalBinding(physical, execution, state);
    sql()
        .execute(
            "UPDATE "
                + TABLE
                + " SET status = 'AUTHORIZED' WHERE execution_digest = ? AND status = 'INSTALL_DISPATCHED'",
            execution.digest());
  }

  private void requireInstallDispatchReady(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.PreparedCapacityInstall prepared,
      OriginalNewCapacityExecution execution) {
    prepared.requireReady();
    if (!clock.instant().isBefore(execution.reservation().expiresAt())) throw unavailable();
  }

  /**
   * Owner-local irreversible closure. No credential, Account transition or expiry inference.
   * Recreated owners use only the original retained identity; this is deliberately not the read
   * RPC.
   */
  public void closeOriginalAttempt(Request request, Result reservation) {
    noSql();
    if (budget == null) {
      within(
          Long.MAX_VALUE,
          owner -> {
            owner.closeOriginalAttempt(request, reservation);
            return null;
          });
      return;
    }
    budget.check();
    Record row =
        sql()
            .fetchOne(
                "SELECT * FROM "
                    + TABLE
                    + " WHERE tenant_id = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ?",
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId(),
                request.admissionAttemptId());
    if (row == null) throw unavailable();
    var execution =
        new OriginalNewCapacityExecution(
            request,
            reservation,
            row.get("transition_id", UUID.class),
            candidateDigest(row),
            row.get("selected_owner_id", String.class),
            row.get("selected_owner_fence", Long.class));
    exact(row, execution);
    Record transition = transition(execution);
    if ("COMMITTED".equals(transition.get("status", String.class))) {
      retainCommittedBeforeCleanup(request, reservation, budget.deadline());
      // Successful positive reconciliation never authorizes the requested negative closure.
      throw unavailable();
    }
    if ("CLOSED".equals(row.get("status", String.class))) {
      Snapshot proof = readExact(request, reservation, false);
      if (!"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(proof.disposition())) throw unavailable();
      return;
    }
    requireClosureSource(execution, transition);
    var candidate =
        CanonicalGameplayOriginalNewCandidate.parseCanonical(
            transition.get("original_new_candidate_bytes", byte[].class));
    var selected = new CurrentOwner(execution.selectedOwnerId(), execution.selectedOwnerFence());
    if ("PROVISIONAL".equals(transition.get("status", String.class))
        && Boolean.TRUE.equals(
            selectedOwner(sql(), candidate, selected, false).get("paused", Boolean.class))) {
      // A paused owner can retain an already committed effect, but must not submit
      // CLOSE to discover it. The independent positive path cannot infer absence.
      retainCommittedBeforeCleanup(request, reservation, budget.deadline());
      throw unavailable();
    }
    var assignment =
        "ABORTED".equals(transition.get("status", String.class))
            ? scopedTags().assignmentForRetainedCapacityExecution(execution.transitionId())
            : scopedTags().assignmentForTransition(execution.transitionId());
    if (!assignment.tenantGameplayTag().equals(row.get("tenant_gameplay_tag", String.class)))
      throw unavailable();
    long result =
        scopedFinalOwner()
            .closeCapacityExecutionOnce(
                execution,
                candidate,
                assignment,
                budget.deadline(),
                submit ->
                    sql()
                        .transactionResult(configuration -> {
                          var tx = DSL.using(configuration);
                          var current = lockSelectedOwner(tx, candidate, selected);
                          if (!Boolean.FALSE.equals(current.get("paused", Boolean.class)))
                            throw unavailable();
                          CanonicalGameplayCapacityEvidenceBudget.requireCharge(
                              tx, execution, assignment.tenantGameplayTag());
                          // Serialize submission with pause. Redis setup and reply wait stay
                          // outside SQL.
                          return submit.get();
                        }));
    if (result == CAPACITY_EXECUTION_COMMITTED_OBSERVED) {
      retainCommittedBeforeCleanup(request, reservation, budget.deadline());
      throw unavailable();
    }
    if (result != CAPACITY_EXECUTION_CLOSED && result != CAPACITY_EXECUTION_CLOSED_OBSERVED)
      throw unavailable();
    Map<String, byte[]> physical = readExecution(execution, assignment.tenantGameplayTag());
    exactPhysicalBinding(physical, execution, "CLOSED");
    try {
      requireCandidateAndIndexes(row, candidate, null, execution, assignment);
    } catch (IllegalStateException servingProofUnavailable) {
      if (result != CAPACITY_EXECUTION_CLOSED_OBSERVED) throw servingProofUnavailable;
      // Serving retirement may follow another exact close. Only independently retained SQL and
      // physical terminal proof can recover this replay; missing serving keys are not evidence.
      Snapshot retained = readExact(request, reservation, false);
      if (!"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(retained.disposition()))
        throw servingProofUnavailable;
      return;
    }
    retainClosed(execution);
  }

  private void requireClosureSource(OriginalNewCapacityExecution execution, Record transition) {
    requireClosedTransition(transition);
    if ("ABORTED".equals(transition.get("status", String.class))) {
      var abort =
          CanonicalGameplayBindingInventoryRepository
              .readRetainedDefinitiveFirstNewAccountAbortSourceInTransaction(
                  sql(), execution.transitionId(), false);
      if (!abort.isAccountAborted()) throw unavailable();
    }
  }

  private void retainClosed(OriginalNewCapacityExecution execution) {
    byte[] proof =
        execution.terminalEvidence(
            "NOT_EXECUTED_AFTER_AUTHORIZATION",
            execution.candidateDigest(),
            closedReceipt(execution));
    retainTerminal(execution, "CLOSED", proof);
  }

  /**
   * Owner-local continuation after a lost final reply or process stop. It never dispatches FINAL,
   * issues a credential, or interprets absence as a negative outcome. Serving cleanup must wait for
   * this retained positive evidence (or the independently verified original CLOSE path).
   */
  public Snapshot retainCommittedBeforeCleanup(Request request, Result reservation) {
    return retainCommittedBeforeCleanup(request, reservation, Long.MAX_VALUE);
  }

  public Snapshot retainCommittedBeforeCleanup(Request request, Result reservation, long deadline) {
    return retainCommittedBeforeCleanup(
        request, reservation, OperationDeadline.start(clock, deadline));
  }

  public Snapshot retainCommittedBeforeCleanup(
      Request request, Result reservation, OperationDeadline deadline) {
    noSql();
    if (budget == null)
      return within(
          deadline, owner -> owner.retainCommittedBeforeCleanup(request, reservation, deadline));
    if (budget.deadline().withLimit(deadline).isExpired()) throw unavailable();
    var execution = retainedExecution(request, reservation);
    Record transition = transition(execution);
    if ("PROVISIONAL".equals(transition.get("status", String.class))) {
      // Redis may already contain the irreversible positive effect even when its SQL receipt
      // was not reached. Recover that exact result without the original LOGIN or private grant.
      try (var actual = readProvisionalFinal(execution, transition)) {
        new CanonicalGameplayBindingInventoryRepository(sql())
            .commitOriginalNewFinalAdmission(actual);
      }
    }
    Snapshot snapshot = readExact(request, reservation, true);
    if (!"COMMITTED".equals(snapshot.disposition())) throw unavailable();
    retainTerminal(execution, "COMMITTED", snapshot.canonicalReadback());
    return readExact(request, reservation, false);
  }

  /** The fence owner can observe a physical FINAL before opening its SQL intent transaction. */
  HistoricalFinalReadback readFinalBeforeAccountIntent(
      Request request, Result reservation, long deadline) {
    noSql();
    if (budget == null)
      return within(
          deadline, owner -> owner.readFinalBeforeAccountIntent(request, reservation, deadline));
    budget.check();
    var execution = retainedExecution(request, reservation);
    Record transition = transition(execution);
    if (!"PROVISIONAL".equals(transition.get("status", String.class))) throw unavailable();
    try (var actual = readProvisionalFinal(execution, transition)) {
      var binding = actual.source().candidate().bindingIdentity();
      return new HistoricalFinalReadback(
          binding.accountId(),
          binding.tenantId(),
          binding.playableStateNamespaceId(),
          execution,
          actual.finalSessionSha256(),
          actual.admissionAtMillis(),
          actual.continuityExpiresAtMillis());
    }
  }

  record HistoricalFinalReadback(
      UUID accountId,
      UUID tenantId,
      UUID playableStateNamespaceId,
      OriginalNewCapacityExecution execution,
      String finalSessionSha256,
      long admissionAtMillis,
      long continuityExpiresAtMillis) {}

  private OriginalNewCapacityExecution retainedExecution(Request request, Result reservation) {
    Record row =
        sql()
            .fetchOne(
                "SELECT * FROM "
                    + TABLE
                    + " WHERE tenant_id = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ?",
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId(),
                request.admissionAttemptId());
    if (row == null) throw unavailable();
    var execution =
        new OriginalNewCapacityExecution(
            request,
            reservation,
            row.get("transition_id", UUID.class),
            candidateDigest(row),
            row.get("selected_owner_id", String.class),
            row.get("selected_owner_fence", Long.class));
    exact(row, execution);
    return execution;
  }

  private CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback readProvisionalFinal(
      OriginalNewCapacityExecution execution, Record transition) {
    var candidate =
        CanonicalGameplayOriginalNewCandidate.parseCanonical(
            transition.get("original_new_candidate_bytes", byte[].class));
    var inventory = new CanonicalGameplayBindingInventoryRepository(sql());
    var decision =
        inventory.readAdmissionDecision(execution.transitionId(), candidate.leaseEvidence());
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    return scopedFinalOwner().readCommittedForRetention(source, execution);
  }

  static void retainCommittedInTransaction(
      DSLContext transaction,
      OriginalNewCapacityExecution execution,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionReceipt finalReceipt) {
    String receipt =
        receiptDigest(
            execution,
            finalReceipt.finalSessionSha256(),
            finalReceipt.admissionAtMillis(),
            finalReceipt.continuityExpiresAtMillis(),
            finalReceipt.sessionDurationMillis());
    byte[] proof =
        execution.terminalEvidence(
            "COMMITTED", "sha256:" + finalReceipt.finalSessionSha256(), receipt);
    retainTerminal(transaction, execution, "COMMITTED", proof);
  }

  void retainCommitted(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback actual, long deadline) {
    retainCommitted(actual, OperationDeadline.start(clock, deadline));
  }

  void retainCommitted(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback actual,
      OperationDeadline deadline) {
    noSql();
    if (budget == null) {
      within(
          deadline,
          owner -> {
            owner.retainCommitted(actual, deadline);
            return null;
          });
      return;
    }
    budget.check();
    var execution = actual.execution();
    Record row = find(sql(), execution);
    if (row == null) throw unavailable();
    exact(row, execution);
    // A pre-existing receipt may predate atomic retention. Qualify that historical gap through
    // the exact physical indexes and atomic terminal record before retaining its outcome.
    Snapshot snapshot = readExact(execution.request(), execution.reservation(), true);
    if (!"COMMITTED".equals(snapshot.disposition())) throw unavailable();
    retainTerminal(execution, "COMMITTED", snapshot.canonicalReadback());
  }

  private void retainTerminal(OriginalNewCapacityExecution execution, String status, byte[] proof) {
    sql()
        .transaction(
            configuration -> retainTerminal(DSL.using(configuration), execution, status, proof));
  }

  private static void retainTerminal(
      DSLContext tx, OriginalNewCapacityExecution execution, String status, byte[] proof) {
    Record row =
        tx.fetchOne(
            "SELECT * FROM " + TABLE + " WHERE execution_digest = ? FOR UPDATE",
            execution.digest());
    if (row == null) throw unavailable();
    exact(row, execution);
    String current = row.get("status", String.class);
    if (current.equals(status)) {
      if (!Arrays.equals(proof, row.get("terminal_readback", byte[].class))) throw unavailable();
      return;
    }
    if (!("AUTHORIZED".equals(current)
        || ("CLOSED".equals(status)
            && ("INSTALL_DISPATCHED".equals(current) || "CLOSURE_CLAIMED".equals(current)))))
      throw unavailable();
    if (tx.execute(
            "UPDATE "
                + TABLE
                + " SET status = ?, terminal_readback = ? WHERE execution_digest = ? AND status = ?",
            status,
            proof,
            execution.digest(),
            current)
        != 1) throw unavailable();
  }

  /** Reads the historical acquisition witness using the bounded recovery resource pool. */
  public OriginalNewCapacityExecutionReadGrpcCodec.HistoricalFinalReadback readHistoricalFinal(
      Request request, Result reservation) {
    return withinBackground(
        Long.MAX_VALUE,
        owner -> {
          var receipt =
              new CanonicalGameplayAccountAdmissionBarrierRepository(owner.sql(), clock)
                  .readHistoricalFinalReceipt(
                      request, reservation, owner.budget::boundPostgresReadTransaction)
                  .orElseThrow(CanonicalGameplayOriginalNewCapacityExecutionOwner::unavailable);
          var observation = receipt.observation();
          return new OriginalNewCapacityExecutionReadGrpcCodec.HistoricalFinalReadback(
              receipt.execution(),
              observation.operationId(),
              observation.finalSessionSha256(),
              observation.admissionAtMillis(),
              observation.continuityExpiresAtMillis(),
              observation.inventorySnapshotRevision().toString(),
              observation.cohortDigest(),
              observation.barrierTargetDigest());
        });
  }

  void requireRetainedCommittedOriginal(
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    Record transition =
        sql()
            .fetchOne(
                "SELECT original_new_capacity_execution_digest"
                    + " FROM game_session_canonical_binding_transition WHERE transition_id=?",
                source.candidate().bindingDecisionId());
    if (transition == null) throw unavailable();
    String digest = transition.get(0, String.class);
    Record row =
        sql()
            .fetchOne(
                "SELECT canonical_execution FROM "
                    + TABLE
                    + " WHERE execution_digest=? AND status='COMMITTED'",
                digest);
    if (row == null) throw unavailable();
    var execution = CanonicalGameplayRegionOwnerTransferRepository.decode(row.get(0, byte[].class));
    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.requireExecutionBinding(source, execution);
    var proof = readExact(execution.request(), execution.reservation(), false);
    var receipt =
        source
            .finalReceipt()
            .orElseThrow(CanonicalGameplayOriginalNewCapacityExecutionOwner::unavailable);
    if (!"COMMITTED".equals(proof.disposition())
        || !proof.physicalDigest().equals("sha256:" + receipt.finalSessionSha256())
        || !prior.ownerInstanceId().equals(proof.currentOwnerId())
        || !prior.executorFence().equals(java.math.BigInteger.valueOf(proof.currentOwnerFence()))) {
      throw unavailable();
    }
  }

  /** Authenticated transport calls this read-only method. Absence and contradictions throw. */
  public Snapshot readExact(Request request, Result reservation) {
    return withinBackground(Long.MAX_VALUE, owner -> owner.readExact(request, reservation, false));
  }

  private Snapshot readExact(Request request, Result reservation, boolean verifyForRetention) {
    noSql();
    budget.check();
    Record row =
        sql()
            .fetchOne(
                "SELECT * FROM "
                    + TABLE
                    + " WHERE tenant_id = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ?",
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId(),
                request.admissionAttemptId());
    if (row == null) throw unavailable();
    var execution =
        new OriginalNewCapacityExecution(
            request,
            reservation,
            row.get("transition_id", UUID.class),
            candidateDigest(row),
            row.get("selected_owner_id", String.class),
            row.get("selected_owner_fence", Long.class));
    exact(row, execution);
    Record transition = transition(execution);
    byte[] candidateBytes = transition.get("original_new_candidate_bytes", byte[].class);
    var candidate = CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes);
    if (!execution
        .candidateDigest()
        .equals("sha256:" + OriginalNewCapacityExecution.sha256(candidateBytes)))
      throw unavailable();
    CurrentOwner observedOwner = currentOwner(candidate);
    if (observedOwner.fence() < execution.selectedOwnerFence()
        || (observedOwner.fence() == execution.selectedOwnerFence()
            && !observedOwner.instanceId().equals(execution.selectedOwnerId())))
      throw unavailable();
    if ("COMMITTED".equals(row.get("status", String.class))) {
      String finalDigest = transition.get("original_new_final_session_sha256", String.class);
      var retained =
          requireRetainedCommittedEvidence(
              execution, row, transition, transition.get("status", String.class));
      String receipt = receiptDigest(transition, execution);
      if (!observedOwner.equals(currentOwner(candidate))) throw unavailable();
      return new Snapshot(
          execution,
          "COMMITTED",
          "sha256:" + finalDigest,
          receipt,
          retained,
          observedOwner.instanceId(),
          observedOwner.fence());
    }
    if ("CLOSED".equals(row.get("status", String.class))) {
      requireClosedTransition(transition);
      Map<String, byte[]> tombstone =
          readExecution(execution, row.get("tenant_gameplay_tag", String.class));
      exactPhysicalBinding(tombstone, execution, "CLOSED");
      byte[] retained =
          execution.terminalEvidence(
              "NOT_EXECUTED_AFTER_AUTHORIZATION",
              execution.candidateDigest(),
              closedReceipt(execution));
      if (!Arrays.equals(retained, row.get("terminal_readback", byte[].class))) throw unavailable();
      // Already independently verified closure is the evidence, never absence of serving keys.
      // Keep the exact irreversible tombstone and current-owner check after serving retirement.
      requireClosedTransition(transition(execution));
      if (!observedOwner.equals(currentOwner(candidate))) throw unavailable();
      return new Snapshot(
          execution,
          "NOT_EXECUTED_AFTER_AUTHORIZATION",
          execution.candidateDigest(),
          closedReceipt(execution),
          retained,
          observedOwner.instanceId(),
          observedOwner.fence());
    }
    Map<String, byte[]> physical =
        readExecution(execution, row.get("tenant_gameplay_tag", String.class));
    String state = text(physical.get("state"));
    exactPhysicalBinding(physical, execution, state);
    final String disposition;
    final String physicalDigest;
    final String receiptDigest;
    if ("COMMITTED".equals(state)) {
      if (!verifyForRetention) throw unavailable();
      String finalDigest = transition.get("original_new_final_session_sha256", String.class);
      if (!"COMMITTED".equals(transition.get("status", String.class))
          || !execution
              .digest()
              .equals(transition.get("original_new_capacity_execution_digest", String.class))
          || finalDigest == null) throw unavailable();
      requireCandidateAndIndexes(
          row,
          candidate,
          finalDigest,
          execution,
          scopedTags()
              .readAssignmentForRetainedCapacityExecution(
                  execution.transitionId(), execution.request().targetNamespace()));
      disposition = "COMMITTED";
      physicalDigest = "sha256:" + finalDigest;
      receiptDigest = receiptDigest(transition, execution);
    } else throw unavailable();
    byte[] proof = execution.terminalEvidence(disposition, physicalDigest, receiptDigest);
    Record after = find(sql(), execution);
    exact(Objects.requireNonNull(after), execution);
    if (!row.get("status", String.class).equals(after.get("status", String.class)))
      throw unavailable();
    if (!observedOwner.equals(currentOwner(candidate))) throw unavailable();
    return new Snapshot(
        execution,
        disposition,
        physicalDigest,
        receiptDigest,
        proof,
        observedOwner.instanceId(),
        observedOwner.fence());
  }

  private static void requireClosedTransition(Record transition) {
    String status = transition.get("status", String.class);
    if (!("PROVISIONAL".equals(status) || "ABORTED".equals(status))
        || transition.get("original_new_final_session_sha256") != null
        || transition.get("original_new_capacity_execution_digest") != null
        || transition.get("original_new_admission_at_ms") != null
        || transition.get("original_new_continuity_expires_at_ms") != null
        || transition.get("original_new_session_duration_ms") != null) throw unavailable();
  }

  private static void requireSelectedOwner(
      DSLContext tx, CanonicalGameplayOriginalNewCandidate candidate, CurrentOwner selected) {
    requireSelectedOwner(tx, candidate, selected, false);
  }

  private static void requireSelectedOwner(
      DSLContext tx,
      CanonicalGameplayOriginalNewCandidate candidate,
      CurrentOwner selected,
      boolean allowPausedSkippedSettlement) {
    var binding = candidate.bindingIdentity();
    var current = lockSelectedOwner(tx, candidate, selected);
    if (CanonicalGameplayRegionOwnerTransferRepository.frozen(
        tx, binding.tenantId(), binding.gameInstanceId(), binding.regionId())) throw unavailable();
    Boolean paused = current.get("paused", Boolean.class);
    if (paused == null || (paused && !allowPausedSkippedSettlement)) throw unavailable();
  }

  private static Record lockSelectedOwner(
      DSLContext tx, CanonicalGameplayOriginalNewCandidate candidate, CurrentOwner selected) {
    return selectedOwner(tx, candidate, selected, true);
  }

  private static Record selectedOwner(
      DSLContext tx,
      CanonicalGameplayOriginalNewCandidate candidate,
      CurrentOwner selected,
      boolean lock) {
    var binding = candidate.bindingIdentity();
    Record current =
        tx.fetchOne(
            "SELECT owner_service, owner_instance_id, executor_fence, region_epoch, paused"
                + " FROM game_session_region_runtime_status"
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                + (lock ? " FOR UPDATE" : ""),
            binding.tenantId(),
            binding.gameInstanceId(),
            binding.regionId());
    if (current == null
        || !"game-session-service".equals(current.get("owner_service", String.class))
        || !selected.instanceId().equals(current.get("owner_instance_id", String.class))
        || !Long.valueOf(selected.fence()).equals(current.get("executor_fence", Long.class))
        || !binding
            .regionEpoch()
            .equals(java.math.BigInteger.valueOf(current.get("region_epoch", Long.class))))
      throw unavailable();
    return current;
  }

  private static void requireProvisionalTransitionForCapacity(DSLContext tx, UUID transitionId) {
    if (tx.fetchOne(
            "SELECT 1 FROM game_session_canonical_binding_transition"
                + " WHERE transition_id = ? AND status = 'PROVISIONAL' FOR SHARE",
            transitionId)
        == null) throw unavailable();
  }

  CanonicalGameplayOriginalNewCapacityExecutionOwner forTransferBudget(
      CanonicalGameplayOriginalNewCapacityExecutionBudget operationBudget) {
    return new CanonicalGameplayOriginalNewCapacityExecutionOwner(
        dsl, redis, scripts, clock, tags, operationBudget, null);
  }

  /** Keeps one authenticated non-reconnecting connection for the current transfer readback. */
  <T> T withTransferReadback(Function<CanonicalGameplayOriginalNewCapacityExecutionOwner, T> read) {
    noSql();
    if (budget == null || transferReadConnection != null) throw unavailable();
    budget.check();
    var connection = connectForRead();
    Throwable operationFailure = null;
    try {
      principal(connection.async());
      return read.apply(
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              dsl, redis, scripts, clock, tags, budget, connection));
    } catch (RuntimeException | Error failure) {
      operationFailure = failure;
      throw failure;
    } finally {
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.closeTransferReceiptConnection(
          () ->
              budget.awaitAsyncClose(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection)),
          operationFailure);
    }
  }

  /** Reauthenticates the same retained session at successor commit admission. */
  void requireTransferReadbackConnection() {
    if (transferReadConnection == null || !transferReadConnection.isOpen()) throw unavailable();
    principal(transferReadConnection.async());
    if (!transferReadConnection.isOpen()) throw unavailable();
  }

  /** Fences future work without resolving the retained original or its Account capacity hold. */
  TransferFence fenceForTransfer(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      long deadline) {
    return fenceForTransfer(item, dispatch, deadline, null);
  }

  TransferFence fenceForTransfer(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      long deadline,
      Runnable beforeApply) {
    var operation = OperationDeadline.start(clock, deadline);
    return fenceForTransfer(
        item,
        dispatch,
        operation,
        beforeApply == null
            ? null
            : () -> {
              beforeApply.run();
              return operation;
            });
  }

  TransferFence fenceForTransfer(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline deadline) {
    return fenceForTransfer(item, dispatch, deadline, null);
  }

  TransferFence fenceForTransfer(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline deadline,
      Supplier<OperationDeadline> beforeApply) {
    if (budget == null)
      return within(
          deadline, owner -> owner.fenceForTransfer(item, dispatch, deadline, beforeApply));
    var operation = budget.deadline().withLimit(deadline);
    if (operation.isExpired()) throw unavailable();
    if (dispatch.hasReceipt(item)) {
      var execution = item.execution();
      Record retained = find(sql(), execution);
      if (retained == null) throw unavailable();
      exact(retained, execution);
      CanonicalGameplayCapacityEvidenceBudget.requireCharge(
          sql(), execution, item.assignment().tenantGameplayTag());
      var finalOwner = scopedFinalOwner();
      if (!dispatch.sealed()) {
        var prepared =
            finalOwner.prepareTransferReceipt(
                execution, item.candidate(), item.assignment(), dispatch, operation);
        dispatch.seal(prepared);
      }
      long result =
          finalOwner.applyTransferReceipt(
              execution, item.candidate(), item.assignment(), dispatch, operation, beforeApply);
      if (result == CAPACITY_EXECUTION_COMMITTED_OBSERVED) {
        retainCommittedBeforeCleanup(execution.request(), execution.reservation(), operation);
      } else if (result == CAPACITY_EXECUTION_CLOSED_OBSERVED) {
        retainObservedClosedForTransfer(item);
      } else if (result != CAPACITY_EXECUTION_FENCED_INDETERMINATE
          && result != CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED) throw unavailable();
      return readTransferFence(item, operation);
    }
    UUID dispatchId = dispatch.takeSubmission(item);
    if (dispatchId == null) {
      // A prior one-use dispatch may have observed a terminal hash before SQL retention.
      // Reconcile only exact positive/negative evidence; never submit the fence again.
      var execution = item.execution();
      Map<String, byte[]> physical =
          readExecution(execution, item.assignment().tenantGameplayTag());
      String state = text(physical.get("state"));
      if ("COMMITTED".equals(state)) {
        exactPhysicalBinding(physical, execution, state);
        retainCommittedBeforeCleanup(execution.request(), execution.reservation(), operation);
      } else if ("CLOSED".equals(state)) {
        retainObservedClosedForTransfer(item);
      }
      return readTransferFence(item, operation);
    }
    var execution = item.execution();
    Record row = find(sql(), execution);
    if (row == null) throw unavailable();
    exact(row, execution);
    CanonicalGameplayCapacityEvidenceBudget.requireCharge(
        sql(), execution, item.assignment().tenantGameplayTag());
    // Legacy FENCE keeps the validation callback, not the APPLY-only deadline.
    Runnable beforeFence = beforeApply == null ? null : beforeApply::get;
    long result =
        scopedFinalOwner()
            .fenceCapacityExecutionOnce(
                execution, item.candidate(), item.assignment(), dispatchId, operation, beforeFence);
    if (result == CAPACITY_EXECUTION_COMMITTED_OBSERVED) {
      // Merely seeing a COMMITTED hash must not release old-generation custody.
      retainCommittedBeforeCleanup(execution.request(), execution.reservation(), operation);
    } else if (result == CAPACITY_EXECUTION_CLOSED_OBSERVED) {
      retainObservedClosedForTransfer(item);
    } else if (result != CAPACITY_EXECUTION_FENCED_INDETERMINATE
        && result != CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED) throw unavailable();
    return readTransferFence(item, operation);
  }

  private void retainObservedClosedForTransfer(
      CanonicalGameplayRegionOwnerTransferRepository.Item item) {
    var execution = item.execution();
    Record row = find(sql(), execution);
    if (row == null) throw unavailable();
    exact(row, execution);
    if ("CLOSED".equals(row.get("status", String.class))) {
      if (!"NOT_EXECUTED_AFTER_AUTHORIZATION"
          .equals(readExact(execution.request(), execution.reservation(), false).disposition()))
        throw unavailable();
      return;
    }
    Record transition = transition(execution);
    requireClosureSource(execution, transition);
    if (!Arrays.equals(
        item.candidate().canonicalBytes(),
        transition.get("original_new_candidate_bytes", byte[].class))) throw unavailable();
    var assignment = item.assignment();
    CanonicalGameplayCapacityEvidenceBudget.requireCharge(
        sql(), execution, assignment.tenantGameplayTag());
    exactPhysicalBinding(
        readExecution(execution, assignment.tenantGameplayTag()), execution, "CLOSED");
    requireCandidateAndIndexes(row, item.candidate(), null, execution, assignment);
    retainClosed(execution);
  }

  /** Read only. In particular, a lost/reset denying hash is never recreated by verification. */
  TransferFence readTransferFence(
      CanonicalGameplayRegionOwnerTransferRepository.Item item, long deadline) {
    return readTransferFence(item, OperationDeadline.start(clock, deadline));
  }

  TransferFence readTransferFence(
      CanonicalGameplayRegionOwnerTransferRepository.Item item, OperationDeadline deadline) {
    if (budget == null) return within(deadline, owner -> owner.readTransferFence(item, deadline));
    var operation = budget.deadline().withLimit(deadline);
    if (operation.isExpired()) throw unavailable();
    var execution = item.execution();
    Map<String, byte[]> physical = readExecution(execution, item.assignment().tenantGameplayTag());
    String state = text(physical.get("state"));
    UUID dispatchId = null;
    String committedMetadata = null;
    boolean terminal = !"FENCED_INDETERMINATE".equals(state);
    if (!terminal) {
      if (physical.containsKey("fenceDispatchId")) {
        String encoded = text(physical.get("fenceDispatchId"));
        try {
          dispatchId = UUID.fromString(encoded);
        } catch (IllegalArgumentException invalid) {
          throw unavailable();
        }
        if (dispatchId.equals(new UUID(0, 0)) || !dispatchId.toString().equals(encoded))
          throw unavailable();
      }
      if (physical.size() != (dispatchId == null ? 3 : 4)
          || !Arrays.equals(execution.canonicalBytes(), physical.get("binding"))
          || !execution.digest().equals(text(physical.get("digest")))) throw unavailable();
    } else {
      if (!"COMMITTED".equals(state) && !"CLOSED".equals(state)) throw unavailable();
      exactPhysicalBinding(physical, execution, state);
      Record retained = find(sql(), execution);
      if (retained == null || !state.equals(retained.get("status", String.class)))
        throw unavailable();
      // The immutable terminal reader independently proves the full retained positive/negative
      // result.
      readExact(execution.request(), execution.reservation(), false);
      if ("COMMITTED".equals(state)) {
        // Historical SQL proof alone does not qualify the currently observed transfer hash.
        // Bind all committed metadata to the exact physical finalized session and SQL receipt.
        Record receipt = transition(execution);
        var candidate =
            CanonicalGameplayOriginalNewCandidate.parseCanonical(
                receipt.get("original_new_candidate_bytes", byte[].class));
        String finalDigest = receipt.get("original_new_final_session_sha256", String.class);
        // Ending the admission replaces its session and indexes. Its closing marker, retained
        // first, keeps the exact digest that the physical execution must still carry.
        var closing =
            new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(sql())
                .find(execution.digest())
                .orElse(null);
        if (closing != null
            && (!execution.transitionId().equals(closing.transitionId())
                || !closing.originalFinalSessionSha256().equals(finalDigest))) throw unavailable();
        String sessionSha1 =
            closing != null
                ? closing.originalSessionSha1()
                : requireCandidateAndIndexes(
                    retained, candidate, finalDigest, execution, item.assignment());
        String admissionAt = Long.toString(receipt.get("original_new_admission_at_ms", Long.class));
        String continuityExpiresAt =
            Long.toString(receipt.get("original_new_continuity_expires_at_ms", Long.class));
        if (!sessionSha1.equals(text(physical.get("sessionSha1")))
            || !admissionAt.equals(text(physical.get("admissionAt")))
            || !continuityExpiresAt.equals(text(physical.get("continuityExpiresAt"))))
          throw unavailable();
        committedMetadata = String.join(":", sessionSha1, admissionAt, continuityExpiresAt);
      }
    }
    var receipt =
        CanonicalGameplayRegionOwnerTransferRepository.retainedReceiptForReadback(sql(), item);
    if (receipt != null) {
      long applied =
          scopedFinalOwner()
              .observeAppliedTransferReceipt(
                  execution,
                  item.candidate(),
                  item.assignment(),
                  receipt,
                  committedMetadata,
                  operation,
                  transferReceiptReader);
      long expected =
          switch (state) {
            case "FENCED_INDETERMINATE" -> CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED;
            case "CLOSED" -> CAPACITY_EXECUTION_CLOSED_OBSERVED;
            case "COMMITTED" -> CAPACITY_EXECUTION_COMMITTED_OBSERVED;
            default -> throw unavailable();
          };
      if (applied != expected || (!terminal && !receipt.receiptId().equals(dispatchId)))
        throw unavailable();
    }
    var output = new java.io.ByteArrayOutputStream();
    physical.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(entry -> {
          for (byte[] value : new byte[][] {bytes(entry.getKey()), entry.getValue()}) {
            output.writeBytes(bytes(Integer.toString(value.length)));
            output.write(':');
            output.writeBytes(value);
          }
        });
    return new TransferFence(execution.digest(), output.toByteArray(), dispatchId, terminal);
  }

  /** Only physical inspection above constructs this future-exclusion capability. */
  static final class TransferFence {
    private final String executionDigest;
    private final byte[] canonicalReadback;
    private final UUID completedDispatchId;
    private final boolean terminal;

    private TransferFence(
        String executionDigest,
        byte[] canonicalReadback,
        UUID completedDispatchId,
        boolean terminal) {
      this.executionDigest = executionDigest;
      this.canonicalReadback = canonicalReadback.clone();
      this.completedDispatchId = completedDispatchId;
      this.terminal = terminal;
    }

    String executionDigest() {
      return executionDigest;
    }

    byte[] canonicalReadback() {
      return canonicalReadback.clone();
    }

    boolean provesDispatchEnded(UUID expectedDispatchId) {
      return terminal || expectedDispatchId.equals(completedDispatchId);
    }
  }

  private CurrentOwner currentOwner(CanonicalGameplayOriginalNewCandidate candidate) {
    var binding = candidate.bindingIdentity();
    Record current =
        sql()
            .fetchOne(
                "SELECT owner_service, owner_instance_id, executor_fence FROM game_session_region_runtime_status WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                binding.tenantId(),
                binding.gameInstanceId(),
                binding.regionId());
    if (current == null
        || !"game-session-service".equals(current.get("owner_service", String.class)))
      throw unavailable();
    String instance = current.get("owner_instance_id", String.class);
    Long fence = current.get("executor_fence", Long.class);
    if (!CanonicalGameplayRegionLeaseRedisOwner.isCanonicalOwnerInstance(instance)
        || fence == null
        || fence <= 0) throw unavailable();
    return new CurrentOwner(instance, fence);
  }

  record CurrentOwner(String instanceId, long fence) {}

  private String candidateDigest(Record row) {
    Record transition =
        sql()
            .fetchOne(
                "SELECT original_new_candidate_digest FROM game_session_canonical_binding_transition WHERE transition_id = ?",
                row.get("transition_id", UUID.class));
    if (transition == null) throw unavailable();
    return transition.get("original_new_candidate_digest", String.class);
  }

  private Record transition(OriginalNewCapacityExecution execution) {
    Record row =
        sql()
            .fetchOne(
                "SELECT * FROM game_session_canonical_binding_transition WHERE transition_id = ?",
                execution.transitionId());
    if (row == null) throw unavailable();
    return row;
  }

  private String requireCandidateAndIndexes(
      Record row,
      CanonicalGameplayOriginalNewCandidate candidate,
      String expectedFinalDigest,
      OriginalNewCapacityExecution execution,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
    if (!assignment.tenantGameplayTag().equals(row.get("tenant_gameplay_tag", String.class)))
      throw unavailable();
    var binding = candidate.bindingIdentity();
    String expectedCharacter =
        "{\"sessionId\":\""
            + binding.sessionId()
            + "\",\"gameInstanceId\":\""
            + binding.gameInstanceId()
            + "\",\"bindingGeneration\":\""
            + candidate.transition().bindingGeneration()
            + "\"}";
    var retainedConnection = transferReadConnection;
    StatefulRedisConnection<byte[], byte[]> connection =
        retainedConnection == null ? connectForRead() : retainedConnection;
    try {
      var commands = connection.async();
      if (retainedConnection == null) principal(commands);
      byte[] session =
          bytes(CanonicalGameplaySessionRedisKeys.session(assignment, binding.bindingRef()));
      byte[] character =
          bytes(CanonicalGameplaySessionRedisKeys.characterIndex(assignment, binding.bindingRef()));
      byte[] account =
          bytes(
              CanonicalGameplaySessionRedisKeys.accountTenantIndex(
                  assignment, binding.bindingRef()));
      byte[] tenant =
          bytes(CanonicalGameplaySessionRedisKeys.tenantIndex(assignment, binding.bindingRef()));
      if (!persistent(commands, session, "string")
          || !persistent(commands, character, "string")
          || !Arrays.equals(bytes(expectedCharacter), await(() -> commands.get(character)))
          || !persistent(commands, account, "set")
          || !Boolean.TRUE.equals(
              await(() -> commands.sismember(account, bytes(binding.sessionId()))))
          || !persistent(commands, tenant, "set")
          || !Boolean.TRUE.equals(
              await(() -> commands.sismember(tenant, bytes(binding.sessionId())))))
        throw unavailable();
      byte[] actual = await(() -> commands.get(session));
      try {
        if (expectedFinalDigest == null) {
          if (!Arrays.equals(candidate.canonicalBytes(), actual)) throw unavailable();
        } else {
          if (!expectedFinalDigest.equals(OriginalNewCapacityExecution.sha256(actual)))
            throw unavailable();
          try (var finalSession =
              CanonicalGameplayOriginalNewAuthenticatedSession.parseFinalized(actual, clock)) {
            if (!candidate.equals(finalSession.candidate())) throw unavailable();
          }
          Map<String, byte[]> executionPhysical =
              readExecution(commands, execution, assignment.tenantGameplayTag());
          exactPhysicalBinding(executionPhysical, execution, "COMMITTED");
          if (!text(executionPhysical.get("sessionSha1")).equals(sha1(actual))) throw unavailable();
          Record receipt = transition(execution);
          if (!text(executionPhysical.get("admissionAt"))
                  .equals(Long.toString(receipt.get("original_new_admission_at_ms", Long.class)))
              || !text(executionPhysical.get("continuityExpiresAt"))
                  .equals(
                      Long.toString(
                          receipt.get("original_new_continuity_expires_at_ms", Long.class))))
            throw unavailable();
        }
        return expectedFinalDigest == null ? null : sha1(actual);
      } finally {
        if (actual != null) Arrays.fill(actual, (byte) 0);
      }
    } finally {
      if (retainedConnection == null) {
        budget.awaitAsyncClose(
            CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection));
      }
    }
  }

  private Map<String, byte[]> readExecution(OriginalNewCapacityExecution execution, String tag) {
    if (transferReadConnection != null)
      return readExecution(transferReadConnection.async(), execution, tag);
    StatefulRedisConnection<byte[], byte[]> connection = connectForRead();
    try {
      var commands = connection.async();
      principal(commands);
      return readExecution(commands, execution, tag);
    } finally {
      budget.awaitAsyncClose(
          CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection));
    }
  }

  private Map<String, byte[]> readExecution(
      RedisAsyncCommands<byte[], byte[]> commands,
      OriginalNewCapacityExecution execution,
      String tag) {
    byte[] key =
        bytes(
            CanonicalGameplaySessionRedisKeys.capacityExecution(
                tag, execution.request().admissionAttemptId()));
    if (!persistent(commands, key, "hash")) throw unavailable();
    Map<byte[], byte[]> raw = await(() -> commands.hgetall(key));
    Map<String, byte[]> result = new LinkedHashMap<>();
    raw.forEach((name, value) -> {
      if (result.put(text(name), value) != null) throw unavailable();
    });
    return result;
  }

  /** Replaces only the exact original serving value, then observes the retained fence. */
  void installAdmittedLogoutFence(
      UUID logoutId, OriginalNewCapacityExecution execution, long deadline) {
    admittedLogoutFence(logoutId, execution, deadline, true);
    requireAdmittedLogoutFence(logoutId, execution, deadline);
  }

  /** Observes only the retained tenant-slot fence for an exact admitted original. */
  void requireAdmittedLogoutFence(
      UUID logoutId, OriginalNewCapacityExecution execution, long deadline) {
    admittedLogoutFence(logoutId, execution, deadline, false);
  }

  private void admittedLogoutFence(
      UUID logoutId, OriginalNewCapacityExecution execution, long deadline, boolean dispatch) {
    noSql();
    if (budget == null) {
      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
          clock,
          deadline,
          scoped -> {
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                    dsl, redis, scripts, clock, tags, scoped, null)
                .admittedLogoutFence(logoutId, execution, deadline, dispatch);
            return null;
          });
      return;
    }
    budget.check();
    Record row = find(sql(), execution);
    if (row == null || !"COMMITTED".equals(row.get("status", String.class))) throw unavailable();
    exact(row, execution);
    var intent =
        new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(sql())
            .readExact(execution.digest(), logoutId);
    Record finalTransition = transition(execution);
    byte[] candidateBytes = finalTransition.get("original_new_candidate_bytes", byte[].class);
    if (!"COMMITTED".equals(finalTransition.get("status", String.class))
        || !execution.transitionId().equals(intent.transitionId())
        || !execution
            .digest()
            .equals(finalTransition.get("original_new_capacity_execution_digest", String.class))
        || !intent
            .originalFinalSessionSha256()
            .equals(finalTransition.get("original_new_final_session_sha256", String.class))
        || candidateBytes == null
        || !execution
            .candidateDigest()
            .equals("sha256:" + OriginalNewCapacityExecution.sha256(candidateBytes)))
      throw unavailable();
    var candidate = CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes);
    if (!candidate.bindingDecisionId().equals(intent.transitionId())
        || !candidate.transition().bindingGeneration().equals(intent.bindingGeneration()))
      throw unavailable();
    var assignment = scopedTags().assignmentForRetainedCapacityExecution(intent.transitionId());
    String tag = assignment.tenantGameplayTag();
    if (!tag.equals(row.get("tenant_gameplay_tag", String.class))) throw unavailable();
    var binding = candidate.bindingIdentity();
    var ref = binding.bindingRef();
    byte[][] keys = {
      bytes(CanonicalGameplaySessionRedisKeys.session(assignment, ref)),
      bytes(CanonicalGameplaySessionRedisKeys.characterIndex(assignment, ref)),
      bytes(CanonicalGameplaySessionRedisKeys.accountTenantIndex(assignment, ref)),
      bytes(CanonicalGameplaySessionRedisKeys.tenantIndex(assignment, ref)),
      bytes(
          CanonicalGameplaySessionRedisKeys.capacityExecution(
              tag, execution.request().admissionAttemptId()))
    };
    byte[][] arguments = {
      bytes(binding.tenantId().toString()),
      bytes(binding.accountId().toString()),
      bytes(binding.playableStateNamespaceId().toString()),
      bytes(binding.characterId().toString()),
      bytes(binding.gameInstanceId().toString()),
      bytes(binding.sessionId()),
      bytes(intent.bindingGeneration().toString()),
      bytes(tag),
      bytes(intent.executionDigest()),
      bytes(intent.logoutId().toString()),
      bytes(Long.toString(budget.absoluteDeadlineMillis())),
      execution.canonicalBytes(),
      bytes(intent.originalSessionSha1()),
      bytes(dispatch ? "DISPATCH" : "OBSERVE")
    };
    byte[] script = admittedLogoutScript();
    var connection = connectForRead();
    Throwable operationFailure = null;
    try {
      var commands = connection.async();
      principal(commands);
      String sha = await(() -> commands.scriptLoad(script));
      if (!sha1(script).equals(sha)) throw unavailable();
      Long observation =
          dispatch
              ? await(() -> commands.<Long>evalsha(sha, ScriptOutputType.INTEGER, keys, arguments))
              : await(() ->
                  commands.<Long>evalshaReadOnly(sha, ScriptOutputType.INTEGER, keys, arguments));
      if (!Long.valueOf(2).equals(observation)
          && !(dispatch && Long.valueOf(1).equals(observation))) throw unavailable();
    } catch (RuntimeException | Error failure) {
      operationFailure = failure;
      throw failure;
    } finally {
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.closeTransferReceiptConnection(
          () ->
              budget.awaitAsyncClose(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection)),
          operationFailure);
    }
    budget.check();
  }

  private byte[] admittedLogoutScript() {
    try {
      var descriptor =
          scripts.require(
              CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution.SCRIPT_ID);
      requireAdmittedLogoutDescriptor(descriptor);
      try (var input = getClass().getClassLoader().getResourceAsStream(descriptor.resourcePath())) {
        if (input == null) throw unavailable();
        int maximumBytes = 16 * 1024;
        byte[] script = input.readNBytes(maximumBytes + 1);
        if (script.length == 0
            || script.length > maximumBytes
            || !descriptor.sha256().equals(OriginalNewCapacityExecution.sha256(script))) {
          throw unavailable();
        }
        return script;
      }
    } catch (IOException | RuntimeException failure) {
      throw unavailable();
    }
  }

  private static void requireAdmittedLogoutDescriptor(RedisScriptDescriptor descriptor) {
    var hashTag = RedisScriptDescriptor.HashTagDeclaration.REQUIRED;
    var keys =
        List.of(
            new KeySpec("session", "session:game:", hashTag),
            new KeySpec("characterIndex", "session:game:index:character:", hashTag),
            new KeySpec("accountTenantIndex", "session:game:index:account-tenant:", hashTag),
            new KeySpec("tenantIndex", "session:game:index:tenant:", hashTag),
            new KeySpec("capacityExecution", "session:game:capacity-execution:", hashTag));
    var arguments =
        List.of(
                "tenantId",
                "accountId",
                "playableStateNamespaceId",
                "characterId",
                "gameInstanceId",
                "sessionId",
                "bindingGeneration",
                "tenantGameplayTag",
                "capacityExecutionDigest",
                "logoutId",
                "absoluteDeadlineMillis",
                "capacityExecutionBytes",
                "originalSessionSha1",
                "action")
            .stream()
            .map(ArgumentSpec::new)
            .toList();
    var outcomes =
        List.of(
            new OutcomeSpec(
                "ADMITTED_LOGOUT_FENCE_INSTALLED",
                OutcomeCategory.SUCCESS,
                MutationEffect.MUTATING),
            new OutcomeSpec(
                "ADMITTED_LOGOUT_FENCE_OBSERVED",
                OutcomeCategory.REPLAY,
                MutationEffect.NON_MUTATING),
            new OutcomeSpec(
                "CURRENT_PHYSICAL_STATE_REFUSED",
                OutcomeCategory.STALE,
                MutationEffect.NON_MUTATING),
            new OutcomeSpec(
                "INVALID_ARGUMENTS",
                OutcomeCategory.VALIDATION_FAILURE,
                MutationEffect.NON_MUTATING));
    if (!CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution.RESOURCE_PATH.equals(
            descriptor.resourcePath())
        || !"game-session-service".equals(descriptor.owner())
        || !"gamesession_coord_app".equals(descriptor.principal())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || !keys.equals(descriptor.keys())
        || !arguments.equals(descriptor.arguments())
        || descriptor.category() != RedisScriptDescriptor.ScriptCategory.SESSION_CAS
        || !outcomes.equals(descriptor.outcomes())
        || descriptor.resetSensitivity() != RedisScriptDescriptor.ResetSensitivity.CLUSTER
        || descriptor.lossClass() != RedisScriptDescriptor.LossClass.EMPTY_REDIS_COLD_START_OR_RESET
        || descriptor.compatibilityLevel()
            != RedisScriptDescriptor.CompatibilityLevel.REQUIRES_CLUSTER_RESET
        || !List.of(new RedisScriptDescriptor.SupportedCoexistence("v1", "none"))
            .equals(descriptor.supportedCoexistence())
        || descriptor.legacyPayloadShape() != null) {
      throw unavailable();
    }
  }

  /**
   * Bound connection establishment itself, including DNS/TLS/auth, to the incoming deadline. A late
   * connection cannot escape cancellation into a read; its resource worker retains admission until
   * physical connect and one asynchronous close attempt finish. No shared Redis client's options or
   * connection identity are changed.
   */
  StatefulRedisConnection<byte[], byte[]> connectForRead() {
    if (budget == null) {
      noSql();
      return CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwnedRedisConnection(
          clock, scoped -> connectForRead(redis, scoped));
    }
    return connectForRead(redis, budget);
  }

  /** Shared bounded connector; late physical completion retains the original budget custody. */
  static StatefulRedisConnection<byte[], byte[]> connectForRead(
      RedisClient redis, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var opened =
        new java.util.concurrent.CompletableFuture<StatefulRedisConnection<byte[], byte[]>>();
    long initialRemainingMillis = budget.remainingMillis();
    var attempt = new ConnectAttempt(redis, opened);
    try {
      CONNECTS.execute(attempt);
    } catch (java.util.concurrent.RejectedExecutionException saturated) {
      attempt.abandonAndClose(budget);
      throw unavailable();
    } catch (RuntimeException | Error submissionFailure) {
      attempt.abandonAndClose(budget);
      throw submissionFailure;
    }
    ConnectFailure failureReason = ConnectFailure.LOCAL_BUDGET_EXHAUSTED;
    try {
      long waitMillis = Math.min(initialRemainingMillis, budget.remainingMillis());
      failureReason = ConnectFailure.PHYSICAL_EXECUTION_FAILURE;
      var connection = opened.get(waitMillis, TimeUnit.MILLISECONDS);
      failureReason = ConnectFailure.CLOSED_CONNECTION;
      if (!connection.isOpen()) {
        throw unavailable();
      }
      failureReason = ConnectFailure.INVALID_OPTIONS;
      if (connection.getOptions() == null || connection.getOptions().isAutoReconnect()) {
        throw unavailable();
      }
      // Failure before ownership is returned is disposed by the attempt's connection handoff.
      failureReason = ConnectFailure.LOCAL_BUDGET_EXHAUSTED;
      budget.remainingMillis();
      return connection;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      attempt.abandonAndClose(budget);
      throw unavailable();
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException
        | RuntimeException failure) {
      attempt.abandonAndClose(budget);
      LOG.warn(
          "Bounded Redis connection attempt failed: {}",
          failure instanceof java.util.concurrent.TimeoutException
              ? ConnectFailure.BOUNDED_WAIT_TIMEOUT
              : failureReason);
      throw unavailable();
    } catch (Error failure) {
      attempt.abandonAndClose(budget);
      throw failure;
    }
  }

  private enum ConnectFailure {
    BOUNDED_WAIT_TIMEOUT,
    PHYSICAL_EXECUTION_FAILURE,
    CLOSED_CONNECTION,
    INVALID_OPTIONS,
    LOCAL_BUDGET_EXHAUSTED
  }

  private static final class ConnectAttempt implements Runnable {
    private final java.util.concurrent.CompletableFuture<StatefulRedisConnection<byte[], byte[]>>
        opened;
    private final FutureTask<Void> task;
    private final AtomicBoolean runStarted = new AtomicBoolean();
    private final java.util.concurrent.CompletableFuture<Void> physicalFinished =
        new java.util.concurrent.CompletableFuture<>();

    ConnectAttempt(
        RedisClient redis,
        java.util.concurrent.CompletableFuture<StatefulRedisConnection<byte[], byte[]>> opened) {
      this.opened = opened;
      task =
          new FutureTask<>(() -> {
            try {
              opened.complete(redis.connect(ByteArrayCodec.INSTANCE));
            } catch (RuntimeException failure) {
              opened.completeExceptionally(failure);
            } catch (Error failure) {
              opened.completeExceptionally(failure);
              throw failure;
            }
            return null;
          });
    }

    @Override
    public void run() {
      if (!runStarted.compareAndSet(false, true)) return;
      try {
        task.run();
      } finally {
        physicalFinished.complete(null);
      }
    }

    void abandonAndClose(CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
      // Interrupting Lettuce's blocking wait does not prove its underlying connect has ended.
      if (task.cancel(false) && !runStarted.get()) {
        physicalFinished.complete(null);
      }
      physicalFinished.join();
      // FutureTask cancellation can finish before its connector Runnable starts. Resolving the
      // uncancelled handoff then gives the resource worker sole ownership of any late connection.
      opened.complete(null);
      StatefulRedisConnection<byte[], byte[]> lateConnection =
          opened.handle((connection, failure) -> connection).join();
      if (lateConnection != null) budget.closeAbandonedRedisConnection(lateConnection);
    }
  }

  private long remainingMillis() {
    return budget.remainingMillis();
  }

  private DSLContext sql() {
    return budget.sql(dsl);
  }

  private CanonicalGameplayTenantGameplayTagRepository scopedTags() {
    return tags.withCapacityExecutionDsl(sql());
  }

  private CanonicalGameplayOriginalNewFinalAdmissionRedisOwner scopedFinalOwner() {
    return new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
        redis,
        scripts,
        clock,
        scopedTags(),
        this::connectForRead,
        budget::remainingMillis,
        budget::awaitAsyncClose);
  }

  private <T> T within(
      long deadline,
      java.util.function.Function<CanonicalGameplayOriginalNewCapacityExecutionOwner, T>
          operation) {
    return within(OperationDeadline.start(clock, deadline), operation);
  }

  private <T> T within(
      OperationDeadline deadline,
      java.util.function.Function<CanonicalGameplayOriginalNewCapacityExecutionOwner, T>
          operation) {
    noSql();
    if (budget != null) {
      budget.check();
      return operation.apply(this);
    }
    java.util.function.Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> scopedWork =
        scoped ->
            operation.apply(
                new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                    dsl, redis, scripts, clock, tags, scoped, null));
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock, deadline, scopedWork);
  }

  private <T> T withinBackground(
      long deadline, Function<CanonicalGameplayOriginalNewCapacityExecutionOwner, T> operation) {
    noSql();
    if (budget != null) {
      budget.check();
      return operation.apply(this);
    }
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
        clock,
        deadline,
        scoped ->
            operation.apply(
                new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                    dsl, redis, scripts, clock, tags, scoped, null)));
  }

  private static void exactPhysicalBinding(
      Map<String, byte[]> fields, OriginalNewCapacityExecution execution, String state) {
    int size = "COMMITTED".equals(state) ? 6 : 3;
    if (!("AUTHORIZED".equals(state) || "COMMITTED".equals(state) || "CLOSED".equals(state))
        || fields.size() != size
        || !state.equals(text(fields.get("state")))
        || !Arrays.equals(execution.canonicalBytes(), fields.get("binding"))
        || !execution.digest().equals(text(fields.get("digest")))) throw unavailable();
  }

  private static Record find(DSLContext tx, OriginalNewCapacityExecution execution) {
    return tx.fetchOne(
        "SELECT * FROM " + TABLE + " WHERE execution_digest = ?", execution.digest());
  }

  private static void exact(Record row, OriginalNewCapacityExecution execution) {
    if (!Arrays.equals(execution.canonicalBytes(), row.get("canonical_execution", byte[].class))
        || !execution.transitionId().equals(row.get("transition_id", UUID.class))
        || !execution
            .request()
            .admissionAttemptId()
            .equals(row.get("admission_attempt_id", UUID.class))) throw unavailable();
  }

  static byte[] requireRetainedCommittedEvidence(
      OriginalNewCapacityExecution execution,
      Record row,
      Record transition,
      String transitionState) {
    String finalDigest = transition.get("original_new_final_session_sha256", String.class);
    if (!"COMMITTED".equals(row.get("status", String.class))
        || !"COMMITTED".equals(transitionState)
        || finalDigest == null
        || !execution
            .digest()
            .equals(transition.get("original_new_capacity_execution_digest", String.class)))
      throw unavailable();
    byte[] retained =
        execution.terminalEvidence(
            "COMMITTED", "sha256:" + finalDigest, receiptDigest(transition, execution));
    if (!Arrays.equals(retained, row.get("terminal_readback", byte[].class))) throw unavailable();
    return retained;
  }

  private static String receiptDigest(Record row, OriginalNewCapacityExecution execution) {
    return receiptDigest(
        execution,
        row.get("original_new_final_session_sha256", String.class),
        row.get("original_new_admission_at_ms", Long.class),
        row.get("original_new_continuity_expires_at_ms", Long.class),
        row.get("original_new_session_duration_ms", Long.class));
  }

  private static String receiptDigest(
      OriginalNewCapacityExecution execution,
      String finalSessionSha256,
      long admissionAtMillis,
      long continuityExpiresAtMillis,
      long durationMillis) {
    String receipt =
        execution.digest()
            + "/"
            + finalSessionSha256
            + "/"
            + admissionAtMillis
            + "/"
            + continuityExpiresAtMillis
            + "/"
            + durationMillis;
    return "sha256:" + OriginalNewCapacityExecution.sha256(bytes(receipt));
  }

  private static String closedReceipt(OriginalNewCapacityExecution execution) {
    return "sha256:"
        + OriginalNewCapacityExecution.sha256(
            bytes("CLOSED/" + execution.digest() + "/" + execution.candidateDigest()));
  }

  private boolean persistent(RedisAsyncCommands<byte[], byte[]> commands, byte[] key, String type) {
    return type.equals(await(() -> commands.type(key)))
        && Long.valueOf(-1).equals(await(() -> commands.pttl(key)));
  }

  private void principal(RedisAsyncCommands<byte[], byte[]> commands) {
    if (!"gamesession_coord_app".equals(await(commands::aclWhoami))) throw unavailable();
  }

  private <T> T await(Supplier<RedisFuture<T>> command) {
    long beforeSubmission = remainingMillis();
    RedisFuture<T> future = command.get();
    if (future == null) throw unavailable();
    try {
      return future.get(Math.min(beforeSubmission, remainingMillis()), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      throw unavailable();
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException
        | RuntimeException failure) {
      future.cancel(true);
      throw unavailable();
    }
  }

  private static String sha1(byte[] bytes) {
    try {
      return java.util.HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  private static String text(byte[] bytes) {
    if (bytes == null) throw unavailable();
    for (byte value : bytes) if ((value & 0x80) != 0) throw unavailable();
    return new String(bytes, StandardCharsets.US_ASCII);
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  private static void noSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Original NEW capacity execution is indeterminate");
  }

  public record Snapshot(
      OriginalNewCapacityExecution execution,
      String disposition,
      String physicalDigest,
      String receiptDigest,
      byte[] canonicalReadback,
      String currentOwnerId,
      long currentOwnerFence) {
    public Snapshot {
      canonicalReadback = canonicalReadback.clone();
    }

    @Override
    public byte[] canonicalReadback() {
      return canonicalReadback.clone();
    }

    @Override
    public String toString() {
      return "OriginalNewCapacitySnapshot[redacted]";
    }
  }
}
