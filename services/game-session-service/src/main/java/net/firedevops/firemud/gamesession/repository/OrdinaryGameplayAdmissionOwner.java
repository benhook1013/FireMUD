package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import io.grpc.StatusRuntimeException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence.LeaseKind;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OperationEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRuntimeActorReference.AssignmentOrigin;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands.Placement;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;

/**
 * Explicit ordinary authored-world composition. No default registration exists: the preparation
 * owner must provide the real current Account, Entity, World, issuer and provisional custody.
 */
public final class OrdinaryGameplayAdmissionOwner {
  // Bounds one read-only issuer check, so an unanswered owner refuses rather than stalls a command.
  private static final long ISSUER_READ_MILLIS = 2_000L;

  /**
   * The capacity owner refuses rather than queues, and background work may hold all but this many
   * of its slots. A completion uses one slot at a time.
   */
  private static final int COMPLETIONS =
      CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS
          - CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;

  private static final long COMPLETION_WAIT_MILLIS = 30_000;

  /**
   * How long one PLAY goes on repeating a step that other players' steps got in the way of. Waiting
   * for a turn does not count.
   */
  private static final long CROWDED_NANOS = TimeUnit.SECONDS.toNanos(8);

  private final Semaphore completions = new Semaphore(COMPLETIONS, true);
  private final ThreadLocal<PlayTurn> playTurn = new ThreadLocal<>();
  private final PreparationOwner preparation;
  private final CanonicalGameplayRegionBindingBridgeOwner bridge;
  private final AccountGameplayAdmissionLeaseClient leases;
  private final FinalOwners owners;
  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository reader;
  private final Clock clock;
  private final long sessionDurationMillis;
  private final BiConsumer<Installation, CanonicalPlayableTarget> admittedRegion;

  /**
   * @param admittedRegion told after every verified admission which committed installation and
   *     target it belongs to, so region execution can begin. If it throws, PLAY fails but keeps its
   *     FINAL result, and an exact retry rechecks the admission and calls this again. It must
   *     therefore accept repeated calls for the same installation
   */
  OrdinaryGameplayAdmissionOwner(
      PreparationOwner preparation,
      CanonicalGameplayRegionBindingBridgeOwner bridge,
      AccountGameplayAdmissionLeaseClient leases,
      FinalOwners owners,
      CanonicalGameplayOriginalNewFinalAdmissionReadRepository reader,
      Clock clock,
      long sessionDurationMillis,
      BiConsumer<Installation, CanonicalPlayableTarget> admittedRegion) {
    this.admittedRegion = Objects.requireNonNull(admittedRegion);
    this.preparation = Objects.requireNonNull(preparation);
    this.bridge = Objects.requireNonNull(bridge);
    this.leases = Objects.requireNonNull(leases);
    this.owners = Objects.requireNonNull(owners);
    this.reader = Objects.requireNonNull(reader);
    this.clock = Objects.requireNonNull(clock);
    if (sessionDurationMillis <= 0
        || sessionDurationMillis
            > CanonicalGameplayOriginalNewAuthenticatedSession
                .MAX_CANONICAL_SESSION_DURATION_MILLIS) {
      throw new IllegalArgumentException("Canonical session duration is outside its bound");
    }
    this.sessionDurationMillis = sessionDurationMillis;
  }

  /**
   * The real ordinary preparation owns all upstream effects and exact retry. In particular it must
   * never use run-owned fixture placement, issuer bootstrap or the first-admission waiver.
   */
  @FunctionalInterface
  interface PreparationOwner {
    PreparedOriginal prepare(
        Attempt attempt,
        CurrentJoin join,
        CanonicalGameplayLoginResult login,
        BooleanSupplier current);

    /**
     * Whether durable records show that this attempt cannot be admitted: it was settled, or it
     * ended before its binding was recorded. Ask only while no preparation of it is running.
     */
    default boolean excludesAdmission(UUID transitionId) {
      return false;
    }
  }

  /** The FINAL coordinator and issuer barrier that currently serve one exact public target. */
  interface FinalOwners {
    CanonicalGameplayOriginalNewFinalAdmissionCoordinator finalAdmission(
        CanonicalPlayableTarget target);

    CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier(CanonicalPlayableTarget target);
  }

  record PreparedOriginal(
      CanonicalGameplayAdmissionDecision decision,
      CanonicalInitialPlayerLocationRequest placement,
      CanonicalGameplayRegionLeaseOwner.Installation regionInstallation,
      long observedRoom,
      Supplier<TenantCapacityAdmission.Request> capacityRequest,
      Placement place) {
    PreparedOriginal(
        CanonicalGameplayAdmissionDecision decision,
        CanonicalInitialPlayerLocationRequest placement,
        CanonicalGameplayRegionLeaseOwner.Installation regionInstallation,
        long observedRoom,
        Supplier<TenantCapacityAdmission.Request> capacityRequest) {
      this(decision, placement, regionInstallation, observedRoom, capacityRequest, null);
    }
  }

  public Attempt begin(CurrentJoin join) {
    return new Attempt(this, join);
  }

  /**
   * Players who type PLAY in the same moment share a few execution slots here and serializable
   * transactions at Account. Both refuse the one who comes second, and nothing is wrong. Repeat
   * then what the player's next PLAY would repeat: exactly the same original.
   */
  public Admitted admit(
      Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    var turn = new PlayTurn();
    playTurn.set(turn);
    try {
      return admitWhileCrowded(attempt, join, login, current, turn);
    } finally {
      playTurn.remove();
      if (turn.held) completions.release();
    }
  }

  private Admitted admitWhileCrowded(
      Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current,
      PlayTurn turn) {
    long started = System.nanoTime();
    Supplier<Admitted> step = () -> admitOnce(attempt, join, login, current);
    while (true) {
      try {
        return step.get();
      } catch (RuntimeException failure) {
        long spent = System.nanoTime() - started - turn.waitedNanos;
        if (!isCrowded(failure) || spent >= CROWDED_NANOS) throw failure;
        pause(failure);
        step =
            () ->
                recoverAdmitted(attempt, join.scope(), join.requestId(), login, current)
                    .orElseGet(() -> admitOnce(attempt, join, login, current));
      }
    }
  }

  private static boolean isCrowded(RuntimeException failure) {
    if (failure instanceof DurableCapacityDeniedException) return false;
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable) {
        return true;
      }
      if (cause instanceof StatusRuntimeException status) {
        return switch (status.getStatus().getCode()) {
          case UNAVAILABLE, ABORTED, DEADLINE_EXCEEDED -> true;
          default -> false;
        };
      }
    }
    return false;
  }

  private static void pause(RuntimeException failure) {
    try {
      Thread.sleep(ThreadLocalRandom.current().nextLong(50, 250));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw failure;
    }
  }

  private Admitted admitOnce(
      Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    synchronized (attempt) {
      requireBound(attempt, join.scope(), join.requestId(), login, current);
      attempt.requireNoUnknownFinalDispatch();
      requireCurrent(attempt, join, login, current);
      if (attempt.result != null) {
        var retained = new Admitted(attempt, attempt.result);
        requireAdmitted(retained, join.scope(), join.requestId(), login, current);
        reportRegion(attempt);
        return retained;
      }
      requireSupportedOrdinaryTarget(attempt.target);
      if (attempt.prepared == null) {
        // Set before calling the owner: a thrown or lost preparation reply
        // is not evidence that no upstream effect was attempted.
        attempt.preparationDispatchStarted = true;
        var prepared = preparation.prepare(attempt, join, login, current);
        requirePrepared(attempt, prepared);
        attempt.prepared = prepared;
      }
      return inTurn(
          completionWaitMillis(attempt), () -> completePrepared(attempt, join, login, current));
    }
  }

  /** Caller holds the attempt and a completion turn. Every step here may be repeated exactly. */
  private Admitted completePrepared(
      Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    var prepared = attempt.prepared;
    requirePrepared(attempt, prepared);
    requireCurrent(attempt, join, login, current);
    if (!attempt.bridgeObserved) {
      bridge.bridge(prepared.regionInstallation());
      attempt.bridgeObserved = true;
    }
    requireCurrent(attempt, join, login, current);
    byte[] credential = login.compactJwtBytes();
    byte[] originalLease = prepared.decision().leaseEvidenceJson().getBytes(StandardCharsets.UTF_8);
    try {
      String jwt = new String(credential, StandardCharsets.US_ASCII);
      var decision = prepared.decision();
      if (!attempt.leaseObserved) {
        var committed = leases.finalizeLease(jwt, originalLease, decision.bindingDecisionId());
        attempt.retainFinalizedLeaseBound(decision, committed);
      }
      requireCurrent(attempt, join, login, current);
      if (attempt.capacity == null) {
        var capacity = Objects.requireNonNull(prepared.capacityRequest().get());
        requireCapacity(attempt, capacity);
        attempt.capacity = capacity;
      }
      requireCurrent(attempt, join, login, current);
      var result = attempt.completeOnce(() -> completeOriginal(attempt, jwt));
      // completeOnce retained the exact owner result before a possibly failed transport read.
      var admitted = new Admitted(attempt, result);
      requireAdmitted(admitted, join.scope(), join.requestId(), login, current);
      reportRegion(attempt);
      return admitted;
    } finally {
      Arrays.fill(credential, (byte) 0);
      Arrays.fill(originalLease, (byte) 0);
    }
  }

  private long completionWaitMillis(Attempt attempt) {
    long leaseMillis =
        attempt.prepared.decision().leaseExpiresAtEpochMillis().longValueExact() - clock.millis();
    return Math.min(leaseMillis, COMPLETION_WAIT_MILLIS);
  }

  /**
   * Waits for one of the few completion turns, so that more players than that can type PLAY in the
   * same moment. A caller that gets no turn in time has completed nothing; its prepared attempt
   * stays and the next PLAY repeats it.
   */
  <T> T inTurn(long waitMillis, Supplier<T> completion) {
    var turn = playTurn.get();
    if (turn != null && turn.held) return completion.get();
    takeTurn(waitMillis, turn);
    try {
      return completion.get();
    } finally {
      completions.release();
    }
  }

  private void takeTurn(long waitMillis, PlayTurn turn) {
    long started = System.nanoTime();
    try {
      if (!completions.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
        throw unavailable();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    }
    if (turn != null) turn.waitedNanos += System.nanoTime() - started;
  }

  /** The turn of the PLAY that runs on this thread. */
  private static final class PlayTurn {
    private boolean held;
    private long waitedNanos;
  }

  /**
   * Cancel only a local attempt whose exact scope expired and that either never started preparation
   * or is durably excluded from admission. World keeps a completed placement, which belongs to the
   * character and not to this attempt. An unresolved owner invocation is never abandoned.
   */
  public boolean cancelExpiredUnstartedAttempt(
      Attempt attempt, DirectTextAuthenticatedLobbyScope scope, UUID joinRequestId) {
    Objects.requireNonNull(attempt);
    synchronized (attempt) {
      if (attempt.owner != this
          || scope == null
          || !Arrays.equals(attempt.originalScope.encode(), scope.encode())
          || !attempt.joinRequestId.equals(joinRequestId)
          || attempt.cancelled
          || attempt.result != null
          || scope.issued().isLive(clock)) {
        return false;
      }
      boolean started =
          attempt.preparationDispatchStarted
              || attempt.prepared != null
              || attempt.finalDispatchStarted;
      if (started && !preparation.excludesAdmission(attempt.transitionId)) return false;
      // Fence use of this local identity even if the clock moves backwards.
      attempt.cancelled = true;
      return true;
    }
  }

  /**
   * Permits replacing only the local transport latch after its original session cannot still be
   * current. This neither closes the durable original nor grants a new gameplay admission; the
   * fresh preparation owner must independently resolve all existing owner fences. An attempt that
   * durable records already exclude from FINAL can be replaced at once.
   */
  public boolean mayReplaceExpiredLocalAttempt(Attempt attempt) {
    Objects.requireNonNull(attempt);
    synchronized (attempt) {
      if (attempt.owner != this) return false;
      // An admitted player plays until LOGOUT or the end of the connection, not until a time.
      if (attempt.result != null) return false;
      if (preparation.excludesAdmission(attempt.transitionId)) return true;
      if (!attempt.leaseObserved) return false;
      long now = clock.millis();
      if (now <= 0) return false;
      // No guessed FINAL status: every valid eventual original FINAL admits strictly before its
      // immutable lease expires, and its canonical continuity duration is at most 300 seconds.
      // Use that maximum, not this instance's configured duration, to cover an exact owner retry.
      return now >= attempt.latestPossibleContinuityExpiry;
    }
  }

  /** One exact invocation. Recovery repeats it with the same retained original inputs. */
  private CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult
      completeOriginal(Attempt attempt, String jwt) {
    var decision = attempt.prepared.decision();
    return owners
        .finalAdmission(attempt.target)
        .completeOriginalNew(
            decision,
            jwt,
            attempt.prepared.regionInstallation(),
            sessionDurationMillis,
            decision.leaseExpiresAtEpochMillis().longValueExact(),
            attempt.capacity);
  }

  /**
   * Returns the retained final result, or finishes this connection's own unresolved FINAL.
   *
   * <p>An unresolved FINAL is finished by repeating the exact original invocation while its Account
   * lease lives. The coordinator, not this caller, decides what remains to be done: a PROVISIONAL
   * original reuses its retained capacity outcome and dispatch and observes an already applied
   * FINAL unchanged; a COMMITTED one confirms at Account first and then only reads the final
   * session back. A SQL receipt alone is never treated as success. After the lease this always
   * refuses: only the durable owners may settle the original, and the local latch waits for {@link
   * #mayReplaceExpiredLocalAttempt}.
   *
   * <p>The short JOIN scope is not required again. It was current when this FINAL was dispatched,
   * and the original lease now bounds the operation.
   */
  public Optional<Admitted> recoverAdmitted(
      Attempt attempt,
      DirectTextAuthenticatedLobbyScope scope,
      UUID joinRequestId,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    synchronized (attempt) {
      requireBound(attempt, scope, joinRequestId, login, current);
      if (attempt.hasUnknownFinalDispatch()) {
        requireFinishable(attempt);
        inTurn(
            completionWaitMillis(attempt),
            () -> {
              // The connection may have closed while this waited for its turn.
              requireBound(attempt, scope, joinRequestId, login, current);
              finishUnresolvedFinal(attempt, login);
              return null;
            });
      }
      if (attempt.result == null) return Optional.empty();
      var admitted = new Admitted(attempt, attempt.result);
      requireAdmitted(admitted, scope, joinRequestId, login, current);
      reportRegion(attempt);
      return Optional.of(admitted);
    }
  }

  private void reportRegion(Attempt attempt) {
    admittedRegion.accept(attempt.prepared.regionInstallation(), attempt.target);
  }

  private void requireFinishable(Attempt attempt) {
    if (attempt.prepared == null
        || attempt.capacity == null
        || !attempt.leaseObserved
        || clock.millis()
            >= attempt.prepared.decision().leaseExpiresAtEpochMillis().longValueExact()) {
      throw new RecoveryRequiredException();
    }
  }

  private void finishUnresolvedFinal(Attempt attempt, CanonicalGameplayLoginResult login) {
    requireFinishable(attempt);
    byte[] credential = login.compactJwtBytes();
    try {
      String jwt = new String(credential, StandardCharsets.US_ASCII);
      attempt.finishUnknownFinal(() -> completeOriginal(attempt, jwt));
    } finally {
      Arrays.fill(credential, (byte) 0);
    }
  }

  /**
   * A fresh final owner read, a still OPEN issuer and an ACTIVE Account lineage are required on
   * every use. A player who stays connected may play for as long as these hold: neither the initial
   * LOGIN, the short JOIN scope nor the resume window ends an admission in use. A started, finished
   * or unreadable issuer cutoff and a revoked, stale or unreadable lineage refuse even on the same
   * socket.
   */
  public VerifiedAdmission requireAdmitted(
      Admitted admitted,
      DirectTextAuthenticatedLobbyScope scope,
      UUID joinRequestId,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    Objects.requireNonNull(admitted);
    var attempt = admitted.attempt;
    requireBound(attempt, scope, joinRequestId, login, current);
    var original = admitted.result;
    var actual =
        reader.readOrdinaryAdmission(
            original.finalReadSelector(), attempt.target.targetNamespace());
    if (!original.transitionId().equals(attempt.transitionId)
        || !original.finalSessionSha256().equals(actual.result().canonicalSessionSha256())
        || original.continuityExpiresAtMillis() != actual.result().continuityExpiresAtMillis()
        || !actual.identity().equals(attempt.prepared.decision().candidate())) {
      throw unavailable();
    }
    requireIssuerOpen(attempt.target, actual);
    // Retained Game Session state cannot show an Account revocation, so ask Account every time.
    long askedAt = System.nanoTime();
    leases.requireActiveOriginalNewLineage(original.lineage());
    admitted.confirmedAtNanos = askedAt;
    requireBound(attempt, scope, joinRequestId, login, current);
    return new VerifiedAdmission(actual.identity(), original);
  }

  /**
   * The retained acknowledgement is history: an issuer cutoff moves the issuer-wide control first
   * and closes each barrier later, and changes neither the binding nor its final session. An issuer
   * epoch never reopens, so OPEN observed after the final read also held during it.
   */
  private void requireIssuerOpen(
      CanonicalPlayableTarget target,
      CanonicalGameplayOriginalNewFinalAdmissionReadRepository.OrdinaryAdmissionRead actual) {
    long cutoff = Math.addExact(clock.millis(), ISSUER_READ_MILLIS);
    var open =
        owners
            .issuerBarrier(target)
            .readExistingOpen(
                actual.issuerOperationId(), clock, OperationDeadline.start(clock, cutoff));
    if (!open.tenantId().equals(actual.identity().tenantId())
        || !open.playableStateNamespaceId().equals(actual.identity().playableStateNamespaceId())) {
      throw unavailable();
    }
  }

  private void requireCurrent(
      Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    requireBound(attempt, join.scope(), join.requestId(), login, current);
    join.scope().requireCurrent(join.scope().original(), login, join.scope().transport(), clock);
  }

  private static void requireBound(
      Attempt attempt,
      DirectTextAuthenticatedLobbyScope scope,
      UUID joinRequestId,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    if (attempt.cancelled
        || !current.getAsBoolean()
        || !attempt.scopeRecordId.equals(scope.recordId())
        || !attempt.joinRequestId.equals(joinRequestId)
        || !attempt.target.equals(scope.publicTarget())
        || !attempt.accountId.equals(login.evidence().accountId())
        || !scope.evidence().equals(login.evidence())) throw unavailable();
  }

  private static void requirePrepared(Attempt attempt, PreparedOriginal prepared) {
    Objects.requireNonNull(prepared);
    var decision = Objects.requireNonNull(prepared.decision());
    var candidate = decision.candidate();
    var placement = Objects.requireNonNull(prepared.placement());
    var installation = Objects.requireNonNull(prepared.regionInstallation());
    Objects.requireNonNull(prepared.capacityRequest());
    requireOrdinaryPreseededPlacement(attempt.target, placement);
    if (!attempt.requestId.equals(decision.requestId())
        || !attempt.transitionId.equals(decision.bindingDecisionId())
        || !attempt.sessionId.toString().equals(candidate.sessionId())
        || !attempt.accountId.equals(candidate.accountId())
        || !attempt.target.equals(decision.targetEvidence())
        || decision.expectedOldBindingGeneration() != null
        || !candidate.accountId().toString().equals(placement.getCanonicalAccountUuid())
        || !candidate.characterId().toString().equals(placement.getCharacterUuid())
        || !installation.transitionId.equals(attempt.transitionId)
        || !installation.worldRequest.equals(placement)
        || installation.source.runOwnedFixture()
        || !installation.source.tenantId().equals(candidate.tenantId())
        || !installation.source.gameInstanceId().equals(candidate.gameInstanceId())
        || !installation.source.regionId().equals(candidate.regionId())
        || installation.status.regionEpoch() != candidate.regionEpoch().longValueExact()) {
      throw unavailable();
    }
  }

  private static void requireSupportedOrdinaryTarget(CanonicalPlayableTarget target) {
    // The current original-NEW capacity owner supports only this published policy and scope.
    if (!"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || !"SHARED".equals(target.playableStateScope())) throw unavailable();
  }

  /** Structural precondition only; the private bridge must revalidate actual Entity and World. */
  static void requireOrdinaryPreseededPlacement(
      CanonicalPlayableTarget target, CanonicalInitialPlayerLocationRequest placement) {
    requireSupportedOrdinaryTarget(target);
    var expected = placement.getExpectedTarget();
    if (placement.getSchemaVersion() != 1
        || placement.hasPlayerCreatedOrigin()
        || !placement.hasExpectedTarget()
        || expected.hasFixturePolicySeal()
        || expected.getPublishedReleaseBundleRef().isBlank()
        || !target.canonicalTenantId().toString().equals(expected.getCanonicalTenantUuid())
        || !target.realmId().toString().equals(expected.getRealmUuid())
        || !target.worldSlug().equals(expected.getWorldSlug())
        || !target.realmSlug().equals(expected.getRealmSlug())
        || !target.canonicalGameInstanceId().toString().equals(expected.getGameInstanceId())
        || target.catalogRevision() != expected.getCatalogRevision()
        || !target.canonicalVersionId().toString().equals(expected.getCanonicalVersionUuid())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(expected.getPlayableStateNamespaceUuid())
        || expected.getPlayableStateScope() != PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED
        || target.activeWorldEpoch() != placement.getActiveLifecycleEpoch()) {
      throw unavailable();
    }
    try {
      if (!(CanonicalGameplayActorOrigins.fromWorldRequest(placement) instanceof AssignmentOrigin))
        throw unavailable();
    } catch (IllegalArgumentException malformed) {
      throw unavailable();
    }
  }

  private static void requireCapacity(Attempt attempt, TenantCapacityAdmission.Request capacity) {
    if (!attempt.capacityAttemptId.equals(capacity.admissionAttemptId())
        || RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(
                capacity.evidence().canonicalBytes())
            .isRunOwnedFixtureSource()) throw unavailable();
    OriginalNewCapacityExecution.requireOriginalNewRequest(capacity);
  }

  /** One in-flight original, retained by the exact connection; identifiers are not authority. */
  public static final class Attempt {
    private final OrdinaryGameplayAdmissionOwner owner;
    private final UUID requestId = UUID.randomUUID();
    private final UUID transitionId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();
    private final UUID capacityAttemptId = UUID.randomUUID();
    private final DirectTextAuthenticatedLobbyScope originalScope;
    private final UUID scopeRecordId;
    private final UUID joinRequestId;
    private final UUID accountId;
    private final CanonicalPlayableTarget target;
    private PreparedOriginal prepared;
    private TenantCapacityAdmission.Request capacity;
    private boolean preparationDispatchStarted;
    private volatile boolean cancelled;
    // These avoid reissuing an already observed step, never authorize final admission. The
    // coordinator independently rechecks the actual Account/issuer/region owners.
    private boolean bridgeObserved;
    private boolean leaseObserved;
    private long latestPossibleContinuityExpiry;
    private volatile CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult
        result;

    // Only an exact actually committed original lease supplies this temporal upper bound.
    // It proves expiration, not durable cleanup, lack of admission or an Account rollback.
    void retainFinalizedLeaseBound(
        CanonicalGameplayAdmissionDecision decision, OperationEvidence committed) {
      if (!transitionId.equals(decision.bindingDecisionId())
          || !requestId.equals(decision.requestId())
          || decision.leaseKind() != LeaseKind.NEW_BINDING
          || committed.state() != State.COMMITTED
          || !transitionId.equals(committed.bindingDecisionId())
          || !committed
              .originalLeaseEvidence()
              .canonicalJson()
              .equals(decision.leaseEvidenceJson())) {
        throw unavailable();
      }
      final long latest;
      try {
        long leaseExpiry = decision.leaseExpiresAtEpochMillis().longValueExact();
        if (leaseExpiry <= 0) throw unavailable();
        latest =
            Math.addExact(
                leaseExpiry,
                CanonicalGameplayOriginalNewAuthenticatedSession
                    .MAX_CANONICAL_SESSION_DURATION_MILLIS);
      } catch (ArithmeticException invalid) {
        throw unavailable();
      }
      if (leaseObserved && latest != latestPossibleContinuityExpiry) throw unavailable();
      latestPossibleContinuityExpiry = latest;
      leaseObserved = true;
    }

    private boolean finalDispatchStarted;
    private DurableCapacityDeniedException terminalDenial;

    // A SQL/Redis FINAL receipt may precede Account confirmation. Until the actual
    // coordinator returns, this connection cannot independently prove the latter.
    // Do not start another final operation or infer success from that partial receipt.
    synchronized void requireNoUnknownFinalDispatch() {
      if (hasUnknownFinalDispatch()) throw new RecoveryRequiredException();
    }

    private synchronized boolean hasUnknownFinalDispatch() {
      if (cancelled) throw unavailable();
      if (terminalDenial != null) throw terminalDenial;
      return finalDispatchStarted && result == null;
    }

    synchronized CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult
        completeOnce(
            Supplier<CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult>
                operation) {
      requireNoUnknownFinalDispatch();
      if (result != null) return result;
      finalDispatchStarted = true;
      return retainResult(operation);
    }

    private synchronized void finishUnknownFinal(
        Supplier<CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult>
            sameOperation) {
      if (!hasUnknownFinalDispatch()) throw unavailable();
      retainResult(sameOperation);
    }

    private CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult retainResult(
        Supplier<CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult>
            operation) {
      try {
        result = Objects.requireNonNull(operation.get());
        return result;
      } catch (CapacityRefusedException refused) {
        if (refused.code().supportsDurableDenial() && refused.durableDenialId() != null) {
          // Exact Account denial proves no FINAL admission, not retirement of earlier effects.
          // Retain the attempt and never redispatch or release its custody on this evidence.
          terminalDenial = new DurableCapacityDeniedException(refused);
          throw terminalDenial;
        }
        throw new RecoveryRequiredException(refused);
      } catch (RuntimeException uncertain) {
        throw new RecoveryRequiredException(uncertain);
      }
    }

    private Attempt(OrdinaryGameplayAdmissionOwner owner, CurrentJoin join) {
      this.owner = Objects.requireNonNull(owner);
      originalScope = join.scope();
      scopeRecordId = originalScope.recordId();
      joinRequestId = join.requestId();
      accountId = join.scope().evidence().accountId();
      target = join.scope().publicTarget();
    }

    /**
     * The transition that may hold a committed admission, once a FINAL was dispatched for it. Its
     * durable owner, not this value, decides whether there is an admission to end.
     */
    public synchronized Optional<UUID> possiblyAdmittedTransition() {
      return finalDispatchStarted ? Optional.of(transitionId) : Optional.empty();
    }

    /** The binding that this attempt is known to have been admitted to. Never waits for a PLAY. */
    public Optional<UUID> admittedTransition() {
      return result == null ? Optional.empty() : Optional.of(transitionId);
    }

    /**
     * Takes this PLAY's turn and keeps it until the PLAY ends. The Account lease lives only
     * seconds, so a PLAY waits for its turn before it asks for the lease and never after.
     */
    void keepTurn(Deadline deadline) {
      var turn = owner.playTurn.get();
      if (turn == null || turn.held) return;
      owner.takeTurn(turnWaitMillis(deadline), turn);
      turn.held = true;
    }

    private static long turnWaitMillis(Deadline deadline) {
      return Math.min(deadline.timeRemaining(TimeUnit.MILLISECONDS), COMPLETION_WAIT_MILLIS);
    }

    /** Preparation shares the completions' turns where it uses the slots that they rely on. */
    void inTurn(Deadline deadline, Runnable step) {
      owner.inTurn(
          turnWaitMillis(deadline),
          () -> {
            step.run();
            return null;
          });
    }

    void requireJoin(CurrentJoin join) {
      if (originalScope != join.scope() && !scopeRecordId.equals(join.scope().recordId())
          || !joinRequestId.equals(join.requestId())
          || !target.equals(join.scope().publicTarget())
          || !accountId.equals(join.scope().evidence().accountId())) throw unavailable();
    }

    UUID requestId() {
      return requestId;
    }

    UUID transitionId() {
      return transitionId;
    }

    UUID sessionId() {
      return sessionId;
    }

    UUID capacityAttemptId() {
      return capacityAttemptId;
    }
  }

  public static final class Admitted {
    private final Attempt attempt;
    private final CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result;
    private volatile long confirmedAtNanos;

    private Admitted(
        Attempt attempt,
        CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result) {
      this.attempt = attempt;
      this.result = result;
    }

    public UUID transitionId() {
      return result.transitionId();
    }

    AdmittedSessions.Binding binding() {
      var decision = attempt.prepared.decision();
      return new AdmittedSessions.Binding(decision.candidate(), decision.bindingGeneration());
    }

    Placement place() {
      return Objects.requireNonNull(attempt.prepared.place());
    }

    long observedRoom() {
      return attempt.prepared.observedRoom();
    }

    UUID realmId() {
      return attempt.target.realmId();
    }

    UUID requestId() {
      return attempt.requestId();
    }

    OriginalNewLineage lineage() {
      return result.lineage();
    }

    long continuityExpiresAtMillis() {
      return result.continuityExpiresAtMillis();
    }

    long confirmedAtNanos() {
      return confirmedAtNanos;
    }
  }

  /**
   * Canonical typed identity from the actual final owner read. It exposes no credential material.
   */
  public static final class VerifiedAdmission {
    private final CanonicalGameplayBindingIdentity identity;
    private final UUID originalTransitionId;
    private final String finalSessionSha256;
    private final long continuityExpiresAtMillis;

    private VerifiedAdmission(
        CanonicalGameplayBindingIdentity identity,
        CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result) {
      this.identity = identity;
      originalTransitionId = result.transitionId();
      finalSessionSha256 = result.finalSessionSha256();
      continuityExpiresAtMillis = result.continuityExpiresAtMillis();
    }

    public UUID accountId() {
      return identity.accountId();
    }

    public UUID tenantId() {
      return identity.tenantId();
    }

    public UUID sessionId() {
      return UUID.fromString(identity.sessionId());
    }

    public UUID characterId() {
      return identity.characterId();
    }

    public UUID gameInstanceId() {
      return identity.gameInstanceId();
    }

    public UUID playableStateNamespaceId() {
      return identity.playableStateNamespaceId();
    }

    public String playableStateScope() {
      return identity.playableStateScope();
    }

    public UUID regionId() {
      return identity.regionId();
    }

    public long regionEpoch() {
      return identity.regionEpoch().longValueExact();
    }

    public UUID originalTransitionId() {
      return originalTransitionId;
    }

    public String finalSessionSha256() {
      return finalSessionSha256;
    }

    public long continuityExpiresAtMillis() {
      return continuityExpiresAtMillis;
    }
  }

  public static final class RegionStartingException extends IllegalStateException {
    RegionStartingException() {
      super("The region has not finished settlement");
    }
  }

  /** Exact original denied; earlier durable work remains under its actual owner's custody. */
  public static final class DurableCapacityDeniedException extends IllegalStateException {
    private DurableCapacityDeniedException(CapacityRefusedException cause) {
      super("Original ordinary gameplay admission was denied by Account", cause);
    }
  }

  /** Exact original unresolved; only its actual owner may reconcile the durable effect. */
  public static final class RecoveryRequiredException extends IllegalStateException {
    private RecoveryRequiredException() {
      super("Original ordinary admission requires owner recovery");
    }

    private RecoveryRequiredException(RuntimeException cause) {
      super("Original ordinary admission requires owner recovery", cause);
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Current ordinary gameplay admission is unavailable");
  }
}
