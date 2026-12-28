package net.firedevops.firemud.accountservice.service.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * One Account-global credential-attempt owner. It never receives a secret, looks up an Account,
 * creates a security lock, changes a session, or authenticates transport custody itself.
 */
public final class AccountCredentialAbuseService {
  private final AccountCredentialAbusePolicySource policies;
  private final Backend store;
  private final Clock clock;
  private final LongSupplier nanoTime;

  public AccountCredentialAbuseService(
      AccountCredentialAbusePolicySource policies, Backend store, Clock clock) {
    this(policies, store, clock, System::nanoTime);
  }

  AccountCredentialAbuseService(
      AccountCredentialAbusePolicySource policies,
      Backend store,
      Clock clock,
      LongSupplier nanoTime) {
    this.policies = policies;
    this.store = store;
    this.clock = Objects.requireNonNull(clock, "Credential-abuse clock is required");
    this.nanoTime =
        Objects.requireNonNull(nanoTime, "Credential-abuse monotonic clock is required");
  }

  /** Called only after the receiving owner authenticates the workload and source carrier. */
  public Decision admit(CredentialSourceContext source, String candidate) {
    return admit(source, candidate, false);
  }

  /** Used only by the player owner, whose exact username lookup supports stored legacy names. */
  Decision admitPlayer(CredentialSourceContext source, String candidate) {
    return admit(source, candidate, true);
  }

  private Decision admit(
      CredentialSourceContext source, String candidate, boolean allowStoredUsernameControls) {
    AccountCredentialAbusePolicy policy = null;
    try {
      if (policies == null || store == null || source == null) return unavailable(null);
      Instant now = clock.instant();
      var snapshot = policies.resolve(now);
      if (snapshot == null || !snapshot.policy().isEffectiveAt(now)) return unavailable(null);
      policy = snapshot.policy();
      var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), snapshot.key());
      long window = Math.floorDiv(now.toEpochMilli(), policy.window().toMillis());
      var buckets =
          new Buckets(
              keys.source(source.literalAddress(), window),
              allowStoredUsernameControls
                  ? keys.playerCandidate(candidate, window)
                  : keys.candidate(candidate, window),
              keys.pressure(window),
              policy.expiryEpochMillis(window));
      return admitFromFacts(policy, buckets, now);
    } catch (RuntimeException unavailable) {
      return unavailable(policy);
    }
  }

  /** Resolve and bind opaque facts before acquiring controlled SQL subject custody. */
  public PreparedAdmission prepare(CredentialSourceContext source, String candidate) {
    try {
      if (policies == null || store == null || source == null) return null;
      Instant now = clock.instant();
      var snapshot = policies.resolve(now);
      if (snapshot == null || !snapshot.policy().isEffectiveAt(now)) return null;
      var policy = snapshot.policy();
      var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), snapshot.key());
      long window = Math.floorDiv(now.toEpochMilli(), policy.window().toMillis());
      long windowStartMillis = Math.multiplyExact(window, policy.window().toMillis());
      var buckets =
          new Buckets(
              keys.source(source.literalAddress(), window),
              keys.candidate(candidate, window),
              keys.pressure(window),
              policy.expiryEpochMillis(window));
      return new PreparedAdmission(
          this, policy, snapshot.key().id(), buckets, windowStartMillis, now);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  /** Read actionable Redis signals only after the controlled owner has claimed SQL custody. */
  public Decision admitPrepared(PreparedAdmission prepared) {
    if (prepared == null || prepared.owner != this) return unavailable(null);
    var policy = prepared.policy;
    try {
      var now = clock.instant();
      if (!policy.isEffectiveAt(now)
          || Math.floorDiv(now.toEpochMilli(), policy.window().toMillis())
              != Math.floorDiv(prepared.windowStartMillis, policy.window().toMillis())) {
        return unavailable(policy);
      }
      return admitFromFacts(policy, prepared.buckets, now);
    } catch (RuntimeException unavailable) {
      return unavailable(policy);
    }
  }

  private Decision admitFromFacts(
      AccountCredentialAbusePolicy policy, Buckets buckets, Instant now) {
    long started = nanoTime.getAsLong();
    var signals = store.admit(policy, buckets, now);
    Instant observedAt = clock.instant();
    if (signals == null
        || !signalWithinSkew(started, policy)
        || !policy.isEffectiveAt(observedAt)
        || observedAt.toEpochMilli() >= buckets.expiryEpochMillis()) return unavailable(policy);
    Optional<Duration> retry = policy.retryAfter(signals);
    if (retry.isPresent()) return new Decision(Outcome.RETRY_LATER, retry.get(), null);
    return new Decision(Outcome.ADMITTED, null, new Permit(this, policy, buckets, started));
  }

  public boolean settleRetainedFailure(AccountCredentialAbuseSettlement facts) {
    try {
      return store != null && store.settleRetainedFailure(facts, clock.instant());
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  public OptionalLong observeRetainedWindow(AccountCredentialAbuseSettlement facts) {
    try {
      return store == null
          ? OptionalLong.empty()
          : store.observeRetainedWindow(facts, clock.instant());
    } catch (RuntimeException unavailable) {
      return OptionalLong.empty();
    }
  }

  public static final class PreparedAdmission {
    private final AccountCredentialAbuseService owner;
    private final AccountCredentialAbusePolicy policy;
    private final String keyId;
    private final Buckets buckets;
    private final long windowStartMillis;
    private final Instant preparedAt;

    private PreparedAdmission(
        AccountCredentialAbuseService owner,
        AccountCredentialAbusePolicy policy,
        String keyId,
        Buckets buckets,
        long windowStartMillis,
        Instant preparedAt) {
      this.owner = owner;
      this.policy = policy;
      this.keyId = keyId;
      this.buckets = buckets;
      this.windowStartMillis = windowStartMillis;
      this.preparedAt = preparedAt;
    }

    public AccountCredentialAbusePolicy policy() {
      return policy;
    }

    public String keyId() {
      return keyId;
    }

    public Buckets buckets() {
      return buckets;
    }

    public long windowStartMillis() {
      return windowStartMillis;
    }

    public Instant preparedAt() {
      return preparedAt;
    }

    public String opaqueCandidate() {
      String prefix =
          AccountCredentialAbuseSubjectKeys.PREFIX + "subject:" + policy.scope() + ":candidate:";
      // The exact namespace comes before the validated colon-free subject segment.
      return buckets
          .candidate()
          .redisKey()
          .substring(prefix.length(), buckets.candidate().redisKey().lastIndexOf(':'));
    }
  }

  /** Local recheck after receiving SQL/request-lock waits; performs no remote operation. */
  public boolean isUsable(Permit permit) {
    if (permit == null || permit.owner != this || permit.consumed.get()) return false;
    try {
      Instant now = clock.instant();
      return permit.policy.isEffectiveAt(now)
          && now.toEpochMilli() < permit.buckets.expiryEpochMillis()
          && signalWithinSkew(permit.signalStartedAtNanos, permit.policy);
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  /**
   * Account's credential owner calls this exactly once after an ordinary failure, outside its SQL
   * rollback boundary. A failed/uncertain accounting result must become abuse-control unavailable.
   */
  public Decision recordFailure(Permit permit) {
    if (permit == null || permit.owner != this || !permit.consumed.compareAndSet(false, true)) {
      return unavailable(null);
    }
    var policy = permit.policy;
    try {
      Instant now = clock.instant();
      if (!policy.isEffectiveAt(now)
          || now.toEpochMilli() >= permit.buckets.expiryEpochMillis()
          || !store.recordFailure(policy, permit.buckets, now)) return unavailable(policy);
      return new Decision(Outcome.FAILURE_RECORDED, null, null);
    } catch (RuntimeException unavailable) {
      return unavailable(policy);
    }
  }

  private static Decision unavailable(AccountCredentialAbusePolicy policy) {
    return new Decision(
        Outcome.UNAVAILABLE, policy == null ? null : policy.unavailableRetry(), null);
  }

  private boolean signalWithinSkew(long startedAtNanos, AccountCredentialAbusePolicy policy) {
    long elapsedNanos = nanoTime.getAsLong() - startedAtNanos;
    return elapsedNanos >= 0L && elapsedNanos <= policy.maximumSignalSkew().toNanos();
  }

  /** Backend is injected only by the owning composition; it is not source or store authority. */
  public interface Backend {
    AccountCredentialAbusePolicy.Signals admit(
        AccountCredentialAbusePolicy policy, Buckets buckets, Instant now);

    boolean recordFailure(AccountCredentialAbusePolicy policy, Buckets buckets, Instant now);

    /** An older persisted debt is never replayed from a live authentication permit. */
    default boolean settleRetainedFailure(AccountCredentialAbuseSettlement facts, Instant now) {
      return false;
    }

    default OptionalLong observeRetainedWindow(
        AccountCredentialAbuseSettlement facts, Instant now) {
      return OptionalLong.empty();
    }
  }

  /** Transport is validated by the receiver but deliberately not part of an allowance key. */
  public record CredentialSourceContext(String literalAddress, Transport transport) {
    public CredentialSourceContext {
      if (literalAddress == null || literalAddress.isBlank() || transport == null) {
        throw new IllegalArgumentException("Credential source context is required");
      }
    }

    @Override
    public String toString() {
      return "CredentialSourceContext[redacted]";
    }
  }

  public enum Transport {
    HTTP,
    TCP_PROXY
  }

  public record Buckets(
      AccountCredentialAbuseSubjectKeys.Subject source,
      AccountCredentialAbuseSubjectKeys.Subject candidate,
      String pressure,
      long expiryEpochMillis) {
    public Buckets {
      Objects.requireNonNull(source);
      Objects.requireNonNull(candidate);
      Objects.requireNonNull(pressure);
      if (expiryEpochMillis < 1
          || expiryEpochMillis > AccountCredentialAbusePolicy.MAX_EXACT_REDIS_INTEGER) {
        throw new IllegalArgumentException("Invalid credential-abuse bucket lifetime");
      }
    }

    @Override
    public String toString() {
      return "CredentialAbuseBuckets[redacted]";
    }
  }

  public enum Outcome {
    ADMITTED,
    FAILURE_RECORDED,
    RETRY_LATER,
    UNAVAILABLE;

    public String refusalCode() {
      return switch (this) {
        case RETRY_LATER -> "AUTH_RETRY_LATER";
        case UNAVAILABLE -> "AUTH_ABUSE_CONTROL_UNAVAILABLE";
        default -> throw new IllegalStateException("This internal outcome is not a refusal");
      };
    }
  }

  public static final class Permit {
    private final AccountCredentialAbuseService owner;
    private final AccountCredentialAbusePolicy policy;
    private final Buckets buckets;
    private final long signalStartedAtNanos;
    private final AtomicBoolean consumed = new AtomicBoolean();

    private Permit(
        AccountCredentialAbuseService owner,
        AccountCredentialAbusePolicy policy,
        Buckets buckets,
        long signalStartedAtNanos) {
      this.owner = owner;
      this.policy = policy;
      this.buckets = buckets;
      this.signalStartedAtNanos = signalStartedAtNanos;
    }

    @Override
    public String toString() {
      return "CredentialAbusePermit[redacted,not-identity-proof]";
    }
  }

  public record Decision(Outcome outcome, Duration retryAfter, Permit permit) {
    public Decision {
      Objects.requireNonNull(outcome);
      if ((outcome == Outcome.ADMITTED) != (permit != null)
          || (outcome == Outcome.RETRY_LATER && retryAfter == null)
          || (retryAfter != null && (retryAfter.isNegative() || retryAfter.isZero()))
          || ((outcome == Outcome.ADMITTED || outcome == Outcome.FAILURE_RECORDED)
              && retryAfter != null)) {
        throw new IllegalArgumentException("Invalid credential-abuse decision");
      }
    }

    @Override
    public String toString() {
      return "CredentialAbuseDecision[" + outcome + "]";
    }
  }
}
