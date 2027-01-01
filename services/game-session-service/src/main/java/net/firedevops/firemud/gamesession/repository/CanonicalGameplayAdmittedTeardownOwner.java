package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.logging.FailureCauses;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.Work;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ends one admitted original NEW binding, in an order that every process can resume from the
 * retained rows alone: close it with the durable intent, let selected effects settle, replace the
 * serving session, retire the account, region and issuer indexes, free the character together with
 * its terminal receipt, and deliver that receipt until Account acknowledges it.
 */
public final class CanonicalGameplayAdmittedTeardownOwner implements AdmittedGameplayTeardown {
  private static final Logger LOG =
      LoggerFactory.getLogger(CanonicalGameplayAdmittedTeardownOwner.class);
  private static final Duration FENCE_LIMIT = Duration.ofSeconds(10);
  private static final Duration TURN_LIMIT = Duration.ofSeconds(10);
  private static final Duration SWEEP_SLICE = Duration.ofSeconds(4);

  /** Returns only after Account's exact acknowledgement; anything else is redelivered. */
  @FunctionalInterface
  public interface ReceiptDelivery {
    void deliver(FinalizedCapacityTerminalReceipt receipt);
  }

  private final CanonicalGameplayAdmittedTeardownRepository teardowns;
  private final CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository intents;
  private final CanonicalGameplayAdmittedTeardownRedisOwner physical;
  private final CanonicalGameplayOriginalNewCapacityExecutionOwner sessions;
  private final CanonicalGameplayIssuerBindingLocalReleaseOperationRepository releases;
  private final CanonicalGameplayIssuerBindingLocalReleaseRedisOwner releaseRedis;
  private final CanonicalGameplayIssuerBindingLocalRetirementOperationRepository retirements;
  private final CanonicalGameplayIssuerBindingLocalRetirementRedisOwner retirementRedis;
  private final ReceiptDelivery account;
  private final Clock clock;
  private final AdmittedTeardownSweep sweep;
  private final Semaphore capacityTurn = new Semaphore(1, true);

  CanonicalGameplayAdmittedTeardownOwner(
      DSLContext dsl,
      RedisClient redis,
      RedisScriptCatalog scripts,
      CanonicalGameplayTenantGameplayTagRepository tags,
      CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerStateSource issuerSource,
      ReceiptDelivery account,
      ConnectedAdmissions connected,
      Clock clock) {
    this.teardowns = new CanonicalGameplayAdmittedTeardownRepository(dsl);
    this.intents = new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(dsl);
    this.physical = new CanonicalGameplayAdmittedTeardownRedisOwner(redis, scripts, tags);
    this.sessions =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(dsl, redis, scripts, clock, tags);
    var projections =
        new CanonicalGameplayIssuerBindingLocalProjectionRepository(dsl, issuerSource);
    this.releases =
        new CanonicalGameplayIssuerBindingLocalReleaseOperationRepository(dsl, issuerSource);
    this.releaseRedis =
        new CanonicalGameplayIssuerBindingLocalReleaseRedisOwner(
            redis, scripts, projections, issuerSource);
    this.retirements =
        new CanonicalGameplayIssuerBindingLocalRetirementOperationRepository(dsl, issuerSource);
    this.retirementRedis =
        new CanonicalGameplayIssuerBindingLocalRetirementRedisOwner(
            redis, scripts, projections, retirements, issuerSource);
    this.account = Objects.requireNonNull(account);
    Objects.requireNonNull(connected);
    this.clock = Objects.requireNonNull(clock);
    this.sweep =
        new AdmittedTeardownSweep(
            duty -> teardowns.claim(duty, clock.millis(), connected.transitionIds()),
            this::resume,
            SWEEP_SLICE);
  }

  @Override
  public Outcome end(UUID transitionId) {

    Work work = teardowns.read(transitionId);
    if (work == null) {
      if (!resolveFinal(transitionId)) return Outcome.NOT_ADMITTED;
      work = teardowns.read(transitionId);
      if (work == null)
        throw new IllegalStateException("Recovered FINAL has no retained admission");
    }
    Outcome outcome = release(work, true);
    if (outcome == Outcome.ENDED && teardowns.claimReceipt(transitionId)) {
      deliver(required(transitionId));
    }
    return outcome;
  }

  private Outcome release(Work work, boolean foreground) {
    UUID transitionId = work.transitionId();
    if (work.logoutId() == null) {
      // One admission has one logout identity, so concurrent LOGOUT, close and expiry agree.
      intents.prepare(
          UUID.nameUUIDFromBytes(work.execution().canonicalBytes()),
          work.candidate(),
          work.finalSessionSha256(),
          work.execution(),
          physical.readSession(work));
      work = required(transitionId);
    }
    if (work.state() == State.OPEN) {
      if (teardowns.effectsUnsettled(transitionId)) return Outcome.CLOSING;
      var closing = work;
      inTurn(() ->
          sessions.installAdmittedLogoutFence(
              closing.logoutId(), closing.execution(), clock.millis() + FENCE_LIMIT.toMillis()));
      if (!teardowns.settle(work)) return Outcome.CLOSING;
      work = required(transitionId);
    }
    if (work.state() == State.SETTLING) {
      physical.retireRegionBinding(work);
      physical.retireAccountMember(work);
      issuerStep(
          foreground,
          () -> {
            var release = releases.prepareOrResume(transitionId);
            releases.completeWithReadback(release, releaseRedis.releaseAndRead(release));
          });
      issuerStep(
          foreground,
          () -> retirementRedis.retireAndRead(retirements.prepareOrResume(transitionId)));
      teardowns.complete(work);
      work = required(transitionId);
    }
    return work.state() == State.TERMINAL || work.state() == State.RETIRED
        ? Outcome.ENDED
        : Outcome.CLOSING;
  }

  /** A sweep must leave busy work for the next pass rather than delay other admissions. */
  private static void issuerStep(boolean foreground, Runnable step) {
    if (foreground) {
      CanonicalGameplayIssuerPartitionBusyException.whileBusy(step);
    } else {
      step.run();
    }
  }

  /**
   * Settles a dispatched FINAL whose caller, connection or process was lost, from the original's
   * own retained identity and without its LOGIN credential. An applied FINAL is retained as the
   * admission it already was. Only after the original lease has ended may the irreversible close be
   * attempted; its owner refuses if FINAL ran, so a missing receipt never counts as a refusal.
   * Returns true only for an admission. An outcome that is still unknown is thrown.
   */
  boolean resolveFinal(UUID transitionId) {
    var original = teardowns.readUnresolvedFinal(transitionId);
    if (original == null || original.closed()) return false;
    var request = original.execution().request();
    var reservation = original.execution().reservation();
    try {
      inTurn(() ->
          sessions.retainCommittedBeforeCleanup(
              request, reservation, clock.millis() + FENCE_LIMIT.toMillis()));
      return true;
    } catch (RuntimeException notObserved) {
      long now = clock.millis();
      if (now < leaseExpiry(original.candidate()) || now < reservation.expiresAt().toEpochMilli())
        throw notObserved;
    }
    inTurn(() -> sessions.closeOriginalAttempt(request, reservation));
    return false;
  }

  /** Resumes a bounded share of each duty. Returns how many attempts were deferred. */
  public int resumeUnfinished() {
    return sweep.run(Duty.RELEASE, Duty.FINAL);
  }

  private boolean resume(Duty duty, UUID transitionId) {
    return switch (duty) {
      case FINAL -> {
        resolveFinal(transitionId);
        yield true;
      }
      case RELEASE -> {
        Work work = teardowns.read(transitionId);
        yield work != null && release(work, false) == Outcome.ENDED;
      }
      case RECEIPT -> deliver(required(transitionId));
    };
  }

  /**
   * The capacity owner refuses rather than queues, and only a few of its slots are for work like
   * this. Teardowns take one at a time, so players who leave in the same moment wait for each other
   * instead of being refused. One that gets no turn is resumed like any other unfinished teardown.
   */
  private void inTurn(Runnable capacityStep) {
    try {
      if (!capacityTurn.tryAcquire(TURN_LIMIT.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("Admitted teardown got no capacity turn");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Admitted teardown was interrupted", interrupted);
    }
    try {
      capacityStep.run();
    } finally {
      capacityTurn.release();
    }
  }

  /** Delivers durable receipts independently of the admission-cleanup sweep. */
  public int resumeReceiptDelivery() {
    return sweep.run(Duty.RECEIPT);
  }

  private static long leaseExpiry(CanonicalGameplayOriginalNewCandidate candidate) {
    return Long.parseLong((String) candidate.leaseEvidence().carrier().get("expiresAt"));
  }

  /** The character is already free, so an unavailable Account only delays its own usage. */
  private boolean deliver(Work work) {
    if (work.state() != State.TERMINAL) return work.state() == State.RETIRED;
    var receipt = teardowns.retainedReceipt(work);
    try {
      account.deliver(receipt);
    } catch (RuntimeException unacknowledged) {
      LOG.warn(
          "Account has not acknowledged a terminal receipt; it will be redelivered causes={}",
          FailureCauses.of(unacknowledged));
      return false;
    }
    teardowns.retire(work);
    return true;
  }

  private Work required(UUID transitionId) {
    var work = teardowns.read(transitionId);
    if (work == null || work.logoutId() == null) {
      throw new IllegalStateException("Admitted teardown lost its retained progress");
    }
    return work;
  }
}
