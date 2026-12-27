package net.firedevops.firemud.accountservice.service;

import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.at;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.conflict;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.number;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.unavailable;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Deadline;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityOriginDecisionRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateExpiredException;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.CapacityException;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.PreAcceptanceExpiredException;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution.Status;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Evidence;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Owner;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.PlayerContext;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.postgresql.jdbc.PgStatement;
import org.postgresql.util.PSQLException;
import org.springframework.dao.CannotSerializeTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unregistered strict Account capacity authority. Caller identity must come from the bounded mTLS
 * receiver. No caller can register a bundle, initialize usage, attest an execution result, or cause
 * a final Game Session/World activation here. World capacity remains held without its current
 * lifecycle/evaluation producer. The scalar shape is deliberately restricted to an exact new player
 * binding; non-expanding recovery stays held until Account has authoritative prior-shape evidence.
 */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Private Account owner collaborators.")
public final class AccountTenantCapacityOwner {
  private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
  private static final String CAPACITY_ATTEMPT_FRESHNESS_CONSTRAINT =
      "account_tenant_capacity_attempt_freshness";
  // Bound uncancellable connection borrows across owner instances, with no waiting task queue.
  private static final Semaphore RETAINED_ADMISSION_READ_SLOTS = new Semaphore(4);
  private static final int MAX_SERIALIZATION_ATTEMPTS = 4;
  private static final long INITIAL_RETRY_DELAY_MILLIS = 5;
  private static final String DEFERRED_EVALUATION_EXPIRED_SQLSTATE = "P1040";

  private final DSLContext dsl;
  private final AccountRepository accounts;
  private final AccountCanonicalRuntimeMembershipSnapshotRepository memberships;
  private final AccountGameplayDelegationIssuanceRepository issuances;
  private final AccountConnectScopeRepository scopes;
  private final AccountTenantCapacityRepository capacity;
  private final AccountCapacityOriginDecisionRepository originDecisions;
  private final TransactionTemplate transaction;
  private final TransactionTemplate retainedAdmissionReadTransaction;
  private final Clock clock;
  private final String namespace;

  public AccountTenantCapacityOwner(
      DSLContext dsl,
      AccountRepository accounts,
      AccountCanonicalRuntimeMembershipSnapshotRepository memberships,
      AccountGameplayDelegationIssuanceRepository issuances,
      AccountConnectScopeRepository scopes,
      PlatformTransactionManager transactions,
      Clock clock,
      String namespace) {
    this.dsl = Objects.requireNonNull(dsl);
    this.accounts = Objects.requireNonNull(accounts);
    this.memberships = Objects.requireNonNull(memberships);
    this.issuances = Objects.requireNonNull(issuances);
    this.scopes = Objects.requireNonNull(scopes);
    this.capacity = new AccountTenantCapacityRepository(dsl);
    this.originDecisions = new AccountCapacityOriginDecisionRepository(dsl);
    this.clock = Objects.requireNonNull(clock);
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Namespace required");
    this.namespace = namespace;
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    transaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    retainedAdmissionReadTransaction = new TransactionTemplate(transactions);
    retainedAdmissionReadTransaction.setPropagationBehavior(
        TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    retainedAdmissionReadTransaction.setIsolationLevel(
        TransactionDefinition.ISOLATION_REPEATABLE_READ);
    retainedAdmissionReadTransaction.setReadOnly(true);
    retainedAdmissionReadTransaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
  }

  /** Reads an exact historical admission outcome without mutating the original attempt. */
  public AdmissionOutcome readRetainedAdmissionOutcome(
      Request request, String authenticatedCaller) {
    return readRetainedAdmission(
        request,
        authenticatedCaller,
        (readDsl, beforeStatement) -> {
          beforeStatement.run();
          var decision =
              new AccountCapacityOriginDecisionRepository(readDsl).readExactDecision(request);
          if (decision == null) throw unavailable();
          Result reservation = findRetainedAdmissionReservation(readDsl, request, beforeStatement);
          if ("ACCEPTED".equals(decision.get("decision", String.class))) {
            if (reservation == null || decision.get("refusal_code", String.class) != null)
              throw unavailable();
            reservation.requireBinding(request);
            return new AdmissionOutcome(reservation, null);
          }
          if (reservation != null || request.capacityRearmFence() != 1) throw unavailable();
          return new AdmissionOutcome(
              null, AccountCapacityOriginDecisionRepository.admissionDenial(decision));
        });
  }

  public record AdmissionOutcome(Result reservation, Refusal denial) {}

  /**
   * Reads only an exact retained reservation without refreshing source evidence or authorizing a
   * new commitment.
   */
  public Result readRetainedAdmissionReservation(Request request, String authenticatedCaller) {
    return readRetainedAdmission(
        request,
        authenticatedCaller,
        (readDsl, beforeStatement) -> {
          Result reservation = findRetainedAdmissionReservation(readDsl, request, beforeStatement);
          if (reservation == null) throw unavailable();
          return reservation;
        });
  }

  private Result findRetainedAdmissionReservation(
      DSLContext readDsl, Request request, Runnable beforeStatement) {
    var retainedCapacity = new AccountTenantCapacityRepository(readDsl);
    beforeStatement.run();
    Record reservation = retainedCapacity.findForReplayReadOnly(request.identity());
    if (reservation == null) return null;
    // PostgreSQL applies statement_timeout per statement, including the evaluation lookup.
    beforeStatement.run();
    return retainedCapacity.exactReadOnly(request, reservation);
  }

  private <T> T readRetainedAdmission(
      Request request, String authenticatedCaller, BiFunction<DSLContext, Runnable, T> read) {
    requireCaller(request, authenticatedCaller);
    if (!TenantCapacityAdmission.expectedWorkload(namespace, Owner.GAME_SESSION)
        .equals(authenticatedCaller)) throw new CapacityException(Failure.PERMISSION_DENIED);
    request.requireStructurallyValid();
    requireSupportedShape(request);
    if (!request.evidence().permitsCreation()) throw unavailable();
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();

    Context caller = Context.current();
    Deadline deadline = transactionDeadline(caller);
    requireAvailable(caller, deadline);
    try (var work = caller.withCancellation()) {
      var result = new CompletableFuture<T>();
      Context.CancellationListener onCancel =
          ignored -> result.completeExceptionally(unavailable());
      work.addListener(onCancel, Runnable::run);
      try {
        startRetainedAdmissionRead(
            RETAINED_ADMISSION_READ_SLOTS,
            work,
            result,
            () -> {
              requireAvailable(work, deadline);
              var attempt =
                  withTimeout(retainedAdmissionReadTransaction, remainingMillis(deadline));
              return attempt.execute(status -> {
                requireAvailable(work, deadline);
                var readDsl = retainedQueryDsl(dsl, work, deadline);
                T value =
                    read.apply(readDsl, () -> boundRetainedAdmissionStatement(work, deadline));
                requireAvailable(work, deadline);
                return value;
              });
            });
        T value = result.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
        requireAvailable(work, deadline);
        if (value == null) throw unavailable();
        return value;
      } catch (TimeoutException timeout) {
        throw unavailable();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable();
      } catch (ExecutionException failed) {
        // A different original or decision is not exact settlement evidence.
        Throwable cause = failed.getCause();
        if (cause instanceof CapacityException failure) {
          if (failure.code() == Failure.IDEMPOTENCY_CONFLICT) throw unavailable();
          throw failure;
        }
        if (hasSqlState(cause, "57014")) throw unavailable(); // PostgreSQL query cancelled.
        if (cause instanceof Error error) throw error;
        if (cause instanceof RuntimeException failure
            && !(failure instanceof IllegalArgumentException)) throw failure;
        throw unavailable();
      } finally {
        work.removeListener(onCancel);
      }
    }
  }

  private static <T> void startRetainedAdmissionRead(
      Semaphore slots, Context work, CompletableFuture<T> result, Supplier<T> transaction) {
    if (!slots.tryAcquire()) throw unavailable();
    try {
      Thread.ofPlatform()
          .daemon(true)
          .inheritInheritableThreadLocals(false)
          .name("account-retained-admission-read")
          .start(() -> {
            T value;
            try {
              try {
                Context previous = work.attach();
                try {
                  value = transaction.get();
                } finally {
                  work.detach(previous);
                }
              } finally {
                // Spring owns the connection until execute returns, including late rollback/close.
                slots.release();
              }
            } catch (RuntimeException | Error failure) {
              result.completeExceptionally(failure);
              return;
            }
            result.complete(value);
          });
    } catch (RuntimeException | Error failure) {
      slots.release();
      throw failure;
    }
  }

  private static void requireAvailable(Context caller, Deadline deadline) {
    if (!stillOpen(caller, deadline)) throw unavailable();
  }

  private static DSLContext retainedQueryDsl(DSLContext dsl, Context work, Deadline deadline) {
    return dsl.configuration()
        .deriveAppending(
            ExecuteListener.onExecuteStart(
                ctx -> applyRetainedQueryTimeout(ctx.statement(), work, deadline)))
        .dsl();
  }

  private static void applyRetainedQueryTimeout(
      java.sql.PreparedStatement statement, Context caller, Deadline deadline) {
    if (statement == null) throw unavailable();
    requireAvailable(caller, deadline);
    try {
      var pg = statement.unwrap(PgStatement.class);
      long currentTimeout = pg.getQueryTimeoutMs();
      // jOOQ has prepared and bound this exact statement. pgjdbc arms its timer on execute and
      // waits for cancellation to finish before returning the statement to transaction cleanup.
      long remaining = remainingMillis(deadline);
      pg.setQueryTimeoutMs(currentTimeout == 0 ? remaining : Math.min(currentTimeout, remaining));
    } catch (SQLException unavailableDriverTimeout) {
      throw unavailable();
    }
  }

  private void boundRetainedAdmissionStatement(Context caller, Deadline deadline) {
    requireAvailable(caller, deadline);
    dsl.connection(connection -> {
      requireAvailable(caller, deadline);
      if (connection.getAutoCommit() || !connection.isReadOnly()) throw unavailable();
      int budgetMillis = Math.toIntExact(remainingMillis(deadline));
      try (var restore = boundRetainedSetupResponse(connection, budgetMillis)) {
        setStatementTimeout(connection, remainingMillis(deadline));
      }
    });
    requireAvailable(caller, deadline);
  }

  private static SetupTimeoutRestore boundRetainedSetupResponse(
      Connection connection, int budgetMillis) throws SQLException {
    int priorMillis = connection.getNetworkTimeout();
    if (priorMillis > 0 && priorMillis <= budgetMillis) return () -> {};
    // The first SET LOCAL cannot be protected by its own server-side statement timeout.
    // A JDBC response timeout closes a connection that cannot answer this setup command.
    connection.setNetworkTimeout(Runnable::run, budgetMillis);
    return () -> {
      if (!connection.isClosed()) connection.setNetworkTimeout(Runnable::run, priorMillis);
    };
  }

  @FunctionalInterface
  private interface SetupTimeoutRestore extends AutoCloseable {
    @Override
    void close() throws SQLException;
  }

  public Result commit(Request request, String authenticatedCaller) {
    requireCaller(request, authenticatedCaller);
    request.requireStructurallyValid();
    if (!(request.context() instanceof PlayerContext)) throw unavailable();
    CommitDecision decision =
        commitWithFreshSnapshot(() -> {
          // Replay precedes current sources and quota. A lost refusal response retains its
          // original decision even if capacity becomes available before the caller retries.
          Record existing = capacity.findForReplay(request.identity());
          if (existing != null) {
            return new CommitDecision(capacity.exact(request, existing), null);
          }
          if (request.capacityRearmFence() != 1) throw conflict();
          Refusal retainedDenial = originDecisions.retainedAdmissionDenial(request);
          if (retainedDenial != null) return new CommitDecision(null, retainedDenial);
          originDecisions.requireFreshAttemptBinding(request);
          lockPlayerAccount(request);
          var evidence = request.evidence();
          Instant paidCutoff = capacity.requireRetained(evidence);
          var parsed = currentMembership(request);
          requireSupportedShape(request);
          if (capacity.retainedEvaluationExpired(evidence)) {
            if (!evidence.permitsCreation())
              throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
            return refuseExpired(request);
          }

          // An elapsed exact source can accompany an expiry denial. Mismatched or unavailable
          // sources do not carry that authority.
          var authority = currentAuthority(request, parsed, paidCutoff);
          if (!evidence.permitsCreation()) {
            requireCurrentForWrite(evidence, authority);
            throw new CapacityException(Failure.TENANT_BILLING_BLOCKED);
          }
          Record usage = capacity.usage(request);
          var lifetime = capacity.lifetime(evidence, authority.scopeExpiry());
          if (lifetime.evaluationExpired()) return refuseExpired(request);
          if (lifetime.scopeElapsed()) throw unavailable();
          authority.requireCurrent(clock.instant());
          Optional<Result> reservation;
          try {
            reservation =
                capacity.createWithLockedUsageIfQuotaAvailable(
                    request, usage, evidence.expiresAt());
          } catch (PreAcceptanceExpiredException expired) {
            return refuseExpired(request);
          }
          if (reservation.isPresent()) {
            requireFreshAtCommit(request, authority);
            return new CommitDecision(reservation.orElseThrow(), null);
          }
          // Usage is still locked. Recheck lifetime before making the durable quota decision.
          lifetime = capacity.lifetime(evidence, authority.scopeExpiry());
          if (lifetime.evaluationExpired()) return refuseExpired(request);
          if (lifetime.scopeElapsed()) throw unavailable();
          authority.requireCurrent(clock.instant());
          return new CommitDecision(
              null, originDecisions.refuse(request, Failure.CAPACITY_QUOTA_EXCEEDED));
        });
    // Throw only after the transaction has committed the exact denial.
    if (decision.denial() != null)
      throw new CapacityException(decision.denial().code(), decision.denial().durableDenialId());
    return decision.reservation();
  }

  private CommitDecision refuseExpired(Request request) {
    return new CommitDecision(
        null, originDecisions.refuse(request, Failure.CAPACITY_EVALUATION_EXPIRED));
  }

  private record CommitDecision(Result reservation, Refusal denial) {}

  /**
   * Bounded private lookup of an exact retained outcome, not registered as an RPC. This does not
   * retire an attempt or create a refusal: without a retained reservation or refusal, the result is
   * UNKNOWN. The retirement flag only requires the initial rearm fence on that missing-outcome
   * path. Caller-owned Game Session custody is separate; this result never grants dispatch
   * permission, capacity release, rearm, or negative execution evidence.
   */
  public AccountCapacityOriginResolution resolveOrigin(
      Request request, String authenticatedCaller, boolean retireIfUnaccepted) {
    requireCaller(request, authenticatedCaller);
    request.requireStructurallyValid();
    requireSupportedShape(request);
    return inTransaction(() -> {
      lockPlayerAccount(request);
      Record reservation = capacity.find(request.identity());
      if (reservation != null) {
        Result exact = capacity.exact(request, reservation);
        return new AccountCapacityOriginResolution(
            request,
            Status.RESERVATION_RETAINED,
            exact,
            null,
            AccountCapacityOriginContinuation.retained(
                request,
                exact,
                AccountTenantCapacityRepository.time(reservation, "reconcile_deadline")));
      }
      Record decision = originDecisions.find(request);
      if (decision != null) {
        if (!"NO_ACCEPT".equals(decision.get("decision", String.class))) throw unavailable();
        return new AccountCapacityOriginResolution(
            request, Status.NO_ACCEPT_RETAINED, null, decision.get("decision_id", UUID.class));
      }
      if (!retireIfUnaccepted)
        return new AccountCapacityOriginResolution(request, Status.UNKNOWN, null, null);
      // A missing initial reservation cannot authorize a made-up later rearm attempt.
      if (request.capacityRearmFence() != 1) throw conflict();
      // No exact denial was retained. Independent origin retirement is not authorized here.
      return new AccountCapacityOriginResolution(request, Status.UNKNOWN, null, null);
    });
  }

  /**
   * Retains the unique receipt and subtracts exactly its units from used capacity in one
   * transaction. Replay returns without a second decrement; the FINALIZED row is never changed.
   */
  void retireFinalized(FinalizedCapacityTerminalReceipt receipt, String authenticatedCaller) {
    var execution = receipt.execution();
    var request = execution.request();
    requireCaller(request, authenticatedCaller);
    request.requireStructurallyValid();
    requireSupportedShape(request);
    commitWithFreshSnapshot(() -> {
      lockPlayerAccount(request);
      Record row = capacity.find(request.identity());
      if (row == null) throw unavailable();
      Result reservation = capacity.exact(request, row);
      if (reservation.state() != TenantCapacityAdmission.State.FINALIZED) throw unavailable();
      if (!reservation.reservationId().equals(execution.reservation().reservationId())
          || reservation.reservationFence() != execution.reservation().reservationFence()
          || !AccountFinalizedCapacityReadback.matches(
              receipt, row.get("owner_readback", byte[].class))) throw conflict();
      if (!capacity.isRetired(receipt)) capacity.retire(receipt);
      return true;
    });
  }

  /** Only the Account-owned recovery worker calls this after storing terminal no-commit proof. */
  Result rearm(Request prior, Request next, UUID recoveryOwner, long claimFence) {
    prior.requireCommittable();
    next.requireCommittable();
    if (!prior.identity().equals(next.identity())
        || prior.admissionAttemptId().equals(next.admissionAttemptId())
        || next.capacityRearmFence() != Math.incrementExact(prior.capacityRearmFence())
        || !prior.context().equals(next.context())
        || prior.operation() != next.operation()
        || !prior.priorShape().equals(next.priorShape())
        || !prior.requestedShape().equals(next.requestedShape())
        || !Objects.equals(prior.capacityDelta(), next.capacityDelta())
        || !Objects.equals(
            prior.evidence().fields().get("authorityTuple"),
            next.evidence().fields().get("authorityTuple"))) throw conflict();
    return commitWithFreshSnapshot(() -> {
      lockPlayerAccount(next);
      Record row = capacity.find(prior.identity());
      if (row == null) throw conflict();
      if (next.admissionAttemptId().equals(row.get("admission_attempt_id", UUID.class))) {
        capacity.requirePriorHistory(prior, next);
        return capacity.exact(next, row);
      }
      capacity.exact(prior, row);
      requireClaim(row, recoveryOwner, claimFence, clock.instant());
      if (!"RESERVED".equals(row.get("state", String.class))
          || !"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(row.get("execution_status", String.class))
          || row.get("owner_readback", byte[].class) == null) throw conflict();
      Instant paidCutoff = capacity.requireRetained(next.evidence());
      capacity.requireFresh(next.evidence());
      var authority = currentAuthority(next, currentMembership(next), paidCutoff);
      requireSupportedShape(next);
      // Match the fresh reservation/refusal path before arbitrating the attempt UUID.
      capacity.usage(next);
      requireCurrentForWrite(next.evidence(), authority);
      originDecisions.accept(next);
      requireClaim(row, recoveryOwner, claimFence, clock.instant());
      requireCurrentForWrite(next.evidence(), authority);
      int history =
          dsl.execute(
              "INSERT INTO account_tenant_capacity_attempt_history "
                  + "(tenant_uuid, request_id, admission_id, admission_attempt_id, capacity_rearm_fence, mutation_digest, canonical_payload, owner_readback) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
              prior.identity().tenantId(),
              prior.identity().requestId(),
              prior.identity().admissionId(),
              prior.admissionAttemptId(),
              prior.capacityRearmFence(),
              prior.mutationDigest(),
              CapacityAdmissionDigest.preimage(prior),
              row.get("owner_readback", byte[].class));
      if (history != 1) throw unavailable();
      requireClaim(row, recoveryOwner, claimFence, clock.instant());
      int changed =
          dsl.execute(
              "UPDATE account_tenant_capacity_reservations SET admission_attempt_id = ?, capacity_rearm_fence = ?, reservation_fence = ?, mutation_digest = ?, canonical_payload = ?, evaluation_identity = ?, expires_at = ?::timestamptz, reconcile_deadline = ?::timestamptz, next_reconcile_at = NULL, recovery_attempt_count = 0, execution_status = 'OWNER_EXECUTION_PENDING', owner_readback = NULL, owner_readback_digest = NULL "
                  + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ? AND capacity_rearm_fence = ? AND mutation_digest = ? AND recovery_owner = ? AND recovery_claim_fence = ? AND state = 'RESERVED' AND execution_status = 'NOT_EXECUTED_AFTER_AUTHORIZATION' AND recovery_claim_expires_at > clock_timestamp()",
              next.admissionAttemptId(),
              next.capacityRearmFence(),
              Math.incrementExact(number(row, "reservation_fence")),
              next.mutationDigest(),
              CapacityAdmissionDigest.preimage(next),
              next.evidence().evaluationIdentity(),
              at(next.evidence().expiresAt()),
              at(AccountCapacityOriginContinuation.reconcileDeadline(next.evidence().expiresAt())),
              prior.identity().tenantId(),
              prior.identity().requestId(),
              prior.identity().admissionId(),
              prior.admissionAttemptId(),
              prior.capacityRearmFence(),
              prior.mutationDigest(),
              recoveryOwner,
              claimFence);
      if (changed != 1) throw conflict();
      // Reservation identity and both usage columns are deliberately untouched.
      var result = capacity.exact(next, Objects.requireNonNull(capacity.find(next.identity())));
      requireCurrentForWrite(next.evidence(), authority);
      requireFreshAtCommit(next, authority);
      return result;
    });
  }

  private void requireFreshAtCommit(Request request, AppAuthorityWindow authority) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void beforeCommit(boolean readOnly) {
            requireCurrentForWrite(request.evidence(), authority);
          }
        });
  }

  private void requireCurrentForWrite(Evidence evidence, AppAuthorityWindow authority) {
    var lifetime = capacity.lifetime(evidence, authority.scopeExpiry());
    if (lifetime.evaluationExpired()) throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
    if (lifetime.scopeElapsed()) throw unavailable();
    authority.requireCurrent(clock.instant());
  }

  private RuntimePlayerAdmissionEntitlementEvidence currentMembership(Request request) {
    var evidence = request.evidence();
    if (!(request.context() instanceof PlayerContext player)) throw unavailable();
    var parsed =
        RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(
            request.evidence().canonicalBytes());
    var current =
        qualifiedSource(() -> memberships.readCurrent(player.accountId(), player.tenantId()));
    var fields = evidence.fields();
    if (!current.equals(parsed.membershipSource())) {
      var billing =
          current
              .authorityTuple()
              .tenantBillingCutoff()
              .map(cutoffs -> cutoffs.get(current.tenantId()))
              .orElseThrow(AccountTenantCapacityRepository::unavailable);
      if (Long.parseLong(billing.tenantBillingSequence())
          > Long.parseLong((String) fields.get("tenantBillingSequence")))
        throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
      throw unavailable();
    }
    if (evidence.permitsCreation()
        && (!current.membershipExists()
            || !current.gameplayAdmissionAllowed()
            || !"ACTIVE".equals(current.membershipLifecycleState()))) throw unavailable();
    return parsed;
  }

  private AppAuthorityWindow currentAuthority(
      Request request, RuntimePlayerAdmissionEntitlementEvidence parsed, Instant paidCutoff) {
    CommittedCandidateVerificationData issuance;
    boolean delegationElapsed = false;
    try {
      issuance = currentDelegation(request);
    } catch (CommittedCandidateExpiredException elapsed) {
      issuance = elapsed.verifiedCandidate();
      delegationElapsed = true;
    }
    long now = clock.instant().getEpochSecond();
    if (now < issuance.identity().notBeforeEpochSecond()) throw unavailable();
    delegationElapsed |= now >= issuance.identity().expiresAtEpochSecond();
    return new AppAuthorityWindow(
        issuance.identity().notBeforeEpochSecond(),
        issuance.identity().expiresAtEpochSecond(),
        delegationElapsed,
        exactScopeExpiry(request, parsed),
        paidCutoff);
  }

  private CommittedCandidateVerificationData currentDelegation(Request request) {
    var source = sourceReferences(request.evidence());
    var tokenJti = UUID.fromString((String) source.get("callerTokenJti"));
    CommittedCandidateVerificationData issuance;
    try {
      issuance =
          qualifiedSource(() -> issuances.readCurrentCommittedCandidateByJti(tokenJti))
              .orElseThrow(AccountTenantCapacityRepository::unavailable);
    } catch (CommittedCandidateExpiredException expired) {
      requireExactDelegation(request, source, tokenJti, expired.verifiedCandidate());
      throw expired;
    }
    requireExactDelegation(request, source, tokenJti, issuance);
    return issuance;
  }

  private static void requireExactDelegation(
      Request request,
      Map<?, ?> source,
      UUID tokenJti,
      CommittedCandidateVerificationData issuance) {
    if (!(request.context() instanceof PlayerContext player)) throw unavailable();
    if (!issuance.identity().accountId().equals(player.accountId())
        || !issuance.identity().callerWorkload().equals(request.evidence().callerWorkload())
        || !issuance.identity().callerContextId().toString().equals(source.get("callerContextId"))
        || !issuance.identity().operationId().toString().equals(source.get("callerOperationId"))
        || !issuance.identity().tokenJti().equals(tokenJti)
        || !Instant.ofEpochSecond(issuance.identity().expiresAtEpochSecond())
            .equals(Instant.parse((String) source.get("callerTokenExpiresAt")))
        || !issuance.tokenSha256().equals(source.get("callerTokenSha256"))
        || !issuance
            .canonicalRegistryRecordSha256()
            .equals(source.get("callerRegistryRecordSha256"))
        || !issuance.commitProofSha256().equals(source.get("callerCommitProofSha256")))
      throw unavailable();
  }

  /** Requires the exact retained connect scope and returns its expiry. */
  private Instant exactScopeExpiry(
      Request request, RuntimePlayerAdmissionEntitlementEvidence parsed) {
    if (!(request.context() instanceof PlayerContext player)) throw unavailable();
    var source = sourceReferences(request.evidence());
    var scope =
        qualifiedSource(() ->
                scopes.findCanonicalEvidenceByTokenHash(parsed.verifiedConnectScopeTokenHash()))
            .orElseThrow(AccountTenantCapacityRepository::unavailable);
    if (!scope.accountUuid().equals(player.accountId())
        || !scope.tenantUuid().equals(player.tenantId())
        || !scope.scopeDigest().equals(source.get("scopeDigest"))
        || !scope.gameInstanceUuid().equals(player.gameInstanceId())
        || !scope.playableStateNamespaceUuid().equals(player.playableStateNamespaceId())
        || !scope.realmId().equals(player.realmId())
        || !scope.playableStateScope().equals(player.playableStateScope())) throw unavailable();
    try {
      return Instant.parse(scope.connectScopeExpiresAt());
    } catch (java.time.DateTimeException malformed) {
      throw unavailable();
    }
  }

  // Scope and evaluation share one PostgreSQL sample. The delegating token and the original
  // paid receipt retain their application-clock cutoffs.
  private record AppAuthorityWindow(
      long notBeforeEpochSecond,
      long expiresEpochSecond,
      boolean delegationElapsed,
      Instant scopeExpiry,
      Instant paidCutoff) {
    private void requireCurrent(Instant now) {
      if (delegationElapsed
          || now.getEpochSecond() < notBeforeEpochSecond
          || now.getEpochSecond() >= expiresEpochSecond
          || (paidCutoff != null && !now.isBefore(paidCutoff))) throw unavailable();
    }
  }

  private static Map<?, ?> sourceReferences(Evidence evidence) {
    if (!(evidence.fields().get("sourceReferences") instanceof Map<?, ?> source))
      throw unavailable();
    return source;
  }

  private static <T> T qualifiedSource(Supplier<T> read) {
    try {
      return read.get();
    } catch (CommittedCandidateExpiredException expired) {
      throw expired;
    } catch (IllegalArgumentException | IllegalStateException unqualifiedSource) {
      throw unavailable();
    }
  }

  private static void requireSupportedShape(Request request) {
    if (request.context().owner() != TenantCapacityAdmission.Owner.GAME_SESSION
        || request.operation() != TenantCapacityAdmission.Operation.CAPACITY_CREATING
        || !request.priorShape().equals(new TenantCapacityAdmission.Shape(0, 0, 0))
        || !request.requestedShape().equals(new TenantCapacityAdmission.Shape(1, 0, 0))
        || !Long.valueOf(1).equals(request.capacityDelta())) throw unavailable();
  }

  private void lockPlayerAccount(Request request) {
    if (!(request.context() instanceof PlayerContext player)) throw unavailable();
    accounts
        .findByAccountUuidForUpdate(player.accountId())
        .orElseThrow(AccountTenantCapacityRepository::unavailable);
  }

  private void requireCaller(Request request, String caller) {
    if (request == null || !namespace.equals(request.targetNamespace()))
      throw new CapacityException(Failure.INVALID_ARGUMENT);
    if (!TenantCapacityAdmission.expectedWorkload(namespace, request.context().owner())
            .equals(caller)
        || !request.evidence().callerWorkload().equals(caller))
      throw new CapacityException(Failure.PERMISSION_DENIED);
  }

  static void requireClaim(Record row, UUID owner, long fence, Instant now) {
    if (owner == null
        || !owner.equals(row.get("recovery_owner", UUID.class))
        || fence != number(row, "recovery_claim_fence")
        || !now.isBefore(AccountTenantCapacityRepository.time(row, "recovery_claim_expires_at")))
      throw conflict();
  }

  private <T> T commitWithFreshSnapshot(Supplier<T> action) {
    Context caller = Context.current();
    Deadline retryDeadline = transactionDeadline(caller);
    if (!stillOpen(caller, retryDeadline)) throw unavailable();
    for (int attempt = 1; ; attempt++) {
      try {
        // Each attempt's database waits share the one retry budget.
        return inTransaction(
            () -> {
              if (!stillOpen(caller, retryDeadline)) throw unavailable();
              return action.get();
            },
            retryDeadline);
      } catch (RuntimeException failure) {
        if (hasSqlState(failure, DEFERRED_EVALUATION_EXPIRED_SQLSTATE))
          throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
        // A PostgreSQL serialization failure rolls back the whole transaction. Retry outside
        // that transaction so a concurrent original can become exact replay or conflict.
        if (attempt >= MAX_SERIALIZATION_ATTEMPTS
            || !serializationFailure(failure)
            || !waitForFreshSnapshot(caller, retryDeadline, attempt)) throw failure;
      }
    }
  }

  private static boolean waitForFreshSnapshot(Context caller, Deadline deadline, int attempt) {
    long minimumDelay = INITIAL_RETRY_DELAY_MILLIS << (attempt - 1);
    long delay = ThreadLocalRandom.current().nextLong(minimumDelay, 2 * minimumDelay);
    if (caller.isCancelled() || deadline.timeRemaining(TimeUnit.MILLISECONDS) <= delay) {
      return false;
    }
    try {
      TimeUnit.MILLISECONDS.sleep(delay);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
    return stillOpen(caller, deadline);
  }

  private static boolean capacityAttemptFreshnessFailure(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof PSQLException postgresFailure
          && "23514".equals(postgresFailure.getSQLState())) {
        var serverError = postgresFailure.getServerErrorMessage();
        if (serverError != null
            && CAPACITY_ATTEMPT_FRESHNESS_CONSTRAINT.equals(serverError.getConstraint())) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean serializationFailure(RuntimeException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof CannotSerializeTransactionException) return true;
    }
    return hasSqlState(failure, "40001");
  }

  private static boolean hasSqlState(Throwable failure, String sqlState) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof org.jooq.exception.DataAccessException jooq
              && sqlState.equals(jooq.sqlState())
          || cause instanceof SQLException sql && sqlState.equals(sql.getSQLState())) return true;
    }
    return false;
  }

  <T> T inTransaction(Supplier<T> action) {
    return inTransaction(action, Deadline.after(TRANSACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS));
  }

  private <T> T inTransaction(Supplier<T> action, Deadline budget) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
    long remainingMillis = remainingMillis(budget);
    var attempt = withTimeout(transaction, remainingMillis);
    try {
      return Objects.requireNonNull(
          attempt.execute(status -> {
            AccountTenantCapacityRepository.transaction();
            dsl.connection(connection -> {
              if (connection.getAutoCommit()
                  || connection.isReadOnly()
                  || connection.getTransactionIsolation() != Connection.TRANSACTION_SERIALIZABLE)
                throw unavailable();
              setStatementTimeout(connection, remainingMillis);
            });
            return action.get();
          }));
    } catch (RuntimeException failure) {
      if (capacityAttemptFreshnessFailure(failure))
        throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
      throw failure;
    }
  }

  private static Deadline transactionDeadline(Context caller) {
    Deadline anchor = Deadline.after(0, TimeUnit.NANOSECONDS);
    Deadline local = anchor.offset(TRANSACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    Deadline incoming = caller.getDeadline();
    if (incoming == null) return local;
    try {
      return local.minimum(incoming);
    } catch (AssertionError differentTickers) {
      // Anchor before sampling the foreign ticker so translation cannot extend its budget.
      return local.minimum(
          anchor.offset(incoming.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS));
    }
  }

  private static boolean stillOpen(Context caller, Deadline budget) {
    Deadline incoming = caller.getDeadline();
    return !caller.isCancelled()
        && !budget.isExpired()
        && (incoming == null || !incoming.isExpired());
  }

  private static long remainingMillis(Deadline budget) {
    long remaining = budget.timeRemaining(TimeUnit.MILLISECONDS);
    Deadline incoming = Context.current().getDeadline();
    if (incoming != null)
      remaining = Math.min(remaining, incoming.timeRemaining(TimeUnit.MILLISECONDS));
    if (remaining <= 0) throw unavailable();
    return remaining;
  }

  private static TransactionTemplate withTimeout(
      TransactionTemplate template, long remainingMillis) {
    var attempt =
        new TransactionTemplate(Objects.requireNonNull(template.getTransactionManager()), template);
    // Spring's whole-second timeout is a backstop for PostgreSQL's millisecond statement timeout.
    attempt.setTimeout(
        (int) Math.min(TRANSACTION_TIMEOUT_SECONDS, Math.ceilDiv(remainingMillis, 1000)));
    return attempt;
  }

  private static void setStatementTimeout(Connection connection, long remainingMillis)
      throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("SET LOCAL statement_timeout = " + remainingMillis);
    }
  }
}
