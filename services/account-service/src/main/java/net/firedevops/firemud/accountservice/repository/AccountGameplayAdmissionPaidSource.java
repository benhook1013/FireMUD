package net.firedevops.firemud.accountservice.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ReadFence;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ReconciliationLimits;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit, unregistered paid-source composition for Account's original NEW lease owner.
 *
 * <p>Only the genuine hosting owner reads a current receipt. Every SQL phase constructs that owner
 * on the caller's exact enlisted DSLContext. The opaque preparation and observation retain their
 * originating composition; neither a public receipt record nor raw provider data is an input.
 * Provider observation runs only outside SQL. This component registers no route or provider write.
 */
public final class AccountGameplayAdmissionPaidSource {
  private static final Duration FRESHNESS_LIMIT = Duration.ofSeconds(15);
  private static final JsonMapper BILLING_HINT_JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final String BILLING_SCHEMA_VERSION = "account-hosting-subscription-event/v1";
  private final AccountHostingPlanCatalog plans;
  private final Clock clock;
  private final Duration maxClockSkew;
  private final ReconciliationLimits limits;
  private final AccountHostingSubscriptionLifecyclePolicy policy;
  private final StripeHostingSubscriptionObserver observer;
  private final String namespace;
  private final boolean livemode;

  public AccountGameplayAdmissionPaidSource(
      AccountHostingPlanCatalog plans,
      Clock clock,
      Duration maxClockSkew,
      ReconciliationLimits limits,
      AccountHostingSubscriptionLifecyclePolicy policy,
      StripeHostingSubscriptionObserver observer,
      String namespace,
      boolean livemode) {
    this.plans = Objects.requireNonNull(plans);
    this.clock = Objects.requireNonNull(clock);
    if (maxClockSkew == null
        || maxClockSkew.isNegative()
        || maxClockSkew.compareTo(FRESHNESS_LIMIT) >= 0) {
      throw new IllegalArgumentException("Entitlement clock skew must be in [0, 15 seconds)");
    }
    this.maxClockSkew = maxClockSkew;
    this.limits = Objects.requireNonNull(limits);
    this.policy = Objects.requireNonNull(policy);
    this.observer = Objects.requireNonNull(observer);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Canonical Account workload namespace required");
    }
    this.namespace = namespace;
    this.livemode = livemode;
  }

  Preparation prepare(
      DSLContext exactDsl, String expectedNamespace, UUID tenantId, ObservationBudget budget) {
    requireNamespace(expectedNamespace);
    return new Preparation(
        this, reader(exactDsl).prepareCurrentRead(tenantId, budget != null), budget);
  }

  /**
   * Unlocked routing hint from the exact current tenant source head. The paid lifecycle owner locks
   * its sources first, then the locked selector validates the complete current envelope.
   */
  boolean hasCurrentPaidSourceCandidate(
      DSLContext exactDsl, String expectedNamespace, UUID tenantId) {
    requireNamespace(expectedNamespace);
    Record source =
        exactDsl.fetchOne(
            "SELECT e.payload "
                + "FROM account_tenant_authority_source_records h "
                + "JOIN account_tenant_entitlement_outbox_events e "
                + "ON e.tenant_uuid = h.tenant_uuid "
                + "AND e.tenant_billing_sequence = h.tenant_billing_sequence "
                + "AND e.request_id = h.last_request_id "
                + "AND e.event_id = h.tenant_billing_event_id "
                + "AND e.event_digest = h.tenant_billing_event_digest "
                + "WHERE h.tenant_uuid = ?",
            tenantId);
    if (source == null) return false;
    byte[] payload = source.get("payload", byte[].class);
    if (payload == null || payload.length == 0 || payload.length > 32768) return false;
    try {
      JsonNode envelope = BILLING_HINT_JSON.readTree(payload);
      return envelope != null
          && BILLING_SCHEMA_VERSION.equals(envelope.path("schemaVersion").asText());
    } catch (RuntimeException unreadableHint) {
      return false;
    }
  }

  Observation observe(Preparation preparation) {
    if (preparation == null
        || preparation.owner != this
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Paid NEW observation requires no ambient Account SQL");
    }
    StripeHostingSubscriptionObserver.Result result =
        preparation.budget == null
            ? observer.observe(preparation.fence.binding())
            : observer.observe(
                preparation.fence.binding(),
                preparation.budget.restrict(
                    preparation.fence.observationLimit(),
                    preparation.fence.receiptValidUntil(),
                    clock,
                    System.nanoTime()));
    return new Observation(preparation, result);
  }

  AccountHostingSubscriptionCurrentReceipt readCurrent(
      DSLContext exactDsl, String expectedNamespace, Observation observation) {
    requireNamespace(expectedNamespace);
    if (observation == null || observation.preparation.owner != this) {
      throw new IllegalStateException("Original paid NEW source observation required");
    }
    var receipt = reader(exactDsl).readCurrent(observation.preparation.fence, observation.result);
    requireReceiptStillCurrent(receipt);
    return receipt;
  }

  CommitDeadline requireReceiptStillCurrent(AccountHostingSubscriptionCurrentReceipt receipt) {
    Instant now = clock.instant();
    Instant evaluatedAt = receipt.evaluatedAt();
    Instant validUntil = receipt.validUntil();
    if (evaluatedAt == null || validUntil == null || evaluatedAt.isAfter(now.plus(maxClockSkew))) {
      throw new IllegalStateException("Current paid NEW source has expired");
    }
    Instant freshUntil = evaluatedAt.plus(FRESHNESS_LIMIT.minus(maxClockSkew));
    Instant deadline = freshUntil.isBefore(validUntil) ? freshUntil : validUntil;
    if (!now.isBefore(deadline)) {
      throw new IllegalStateException("Current paid NEW source has expired");
    }
    return new CommitDeadline(clock, deadline);
  }

  static final class CommitDeadline {
    private final Clock clock;
    private final Instant deadline;

    private CommitDeadline(Clock clock, Instant deadline) {
      this.clock = clock;
      this.deadline = deadline;
    }

    long toEpochMilli() {
      return deadline.toEpochMilli();
    }

    void requireStillCurrent() {
      requireBefore(clock.instant(), deadline);
    }

    void requireStillCurrent(long originalLeaseExpiresAtMs) {
      Instant now = clock.instant();
      requireBefore(now, deadline);
      requireBefore(now, Instant.ofEpochMilli(originalLeaseExpiresAtMs));
    }

    private static void requireBefore(Instant now, Instant cutoff) {
      if (!now.isBefore(cutoff)) {
        throw new IllegalStateException("Original paid NEW commit deadline has elapsed");
      }
    }
  }

  private AccountHostingSubscriptionLifecycleRepository reader(DSLContext exactDsl) {
    return new AccountHostingSubscriptionLifecycleRepository(
        exactDsl,
        new AccountSubscriptionIntentRepository(exactDsl, plans),
        clock,
        limits,
        policy,
        namespace,
        livemode);
  }

  private void requireNamespace(String expectedNamespace) {
    if (!namespace.equals(expectedNamespace)) {
      throw new IllegalStateException("Exact Account paid-source namespace required");
    }
  }

  /** One invocation's monotonic provider deadline, restricted by every exact paid receipt. */
  static final class ObservationBudget {
    private final long startedAtNanos;
    private long deadlineNanos;

    ObservationBudget(long startedAtNanos, long deadlineNanos) {
      this.startedAtNanos = startedAtNanos;
      this.deadlineNanos = deadlineNanos;
    }

    static ObservationBudget fromCutoffs(
        long startedAtNanos,
        long sampledAtNanos,
        Deadline callerDeadline,
        long wallRemainingNanos) {
      long wallDeadlineNanos = sampledAtNanos + Math.max(0L, wallRemainingNanos);
      if (callerDeadline == null) {
        return new ObservationBudget(startedAtNanos, wallDeadlineNanos);
      }
      // The wall bound is conservatively anchored before sampling its clock. The RPC's remaining
      // time is relative to a new monotonic sample, not to the start of that earlier clock read.
      long rpcSampledAtNanos = System.nanoTime();
      long rpcRemainingNanos = callerDeadline.timeRemaining(TimeUnit.NANOSECONDS);
      long remainingNanos = Math.min(wallDeadlineNanos - rpcSampledAtNanos, rpcRemainingNanos);
      return new ObservationBudget(startedAtNanos, rpcSampledAtNanos + remainingNanos);
    }

    long restrict(Duration policyLimit, Instant receiptValidUntil, Clock clock, long nowNanos) {
      Instant now = clock.instant();
      if (policyLimit == null
          || policyLimit.isZero()
          || policyLimit.isNegative()
          || receiptValidUntil == null
          || !now.isBefore(receiptValidUntil)) {
        throw new IllegalStateException("Paid NEW observation requires current retained bounds");
      }
      long elapsed = nowNanos - startedAtNanos;
      long remaining = deadlineNanos - nowNanos;
      if (elapsed < 0 || remaining <= 0) {
        throw new IllegalStateException("Paid NEW observation deadline expired");
      }
      // Compare durations first so large retained values never overflow nanosecond conversion.
      Duration timeLeft = Duration.ofNanos(remaining);
      Duration policyLeft = policyLimit.minusNanos(elapsed);
      Duration receiptLeft = Duration.between(now, receiptValidUntil);
      if (policyLeft.compareTo(timeLeft) <= 0) timeLeft = policyLeft.minusNanos(1);
      if (receiptLeft.compareTo(timeLeft) <= 0) timeLeft = receiptLeft.minusNanos(1);
      if (timeLeft.isZero() || timeLeft.isNegative()) {
        throw new IllegalStateException("Paid NEW observation deadline expired");
      }
      deadlineNanos = nowNanos + timeLeft.toNanos();
      return deadlineNanos;
    }
  }

  static final class Preparation {
    private final AccountGameplayAdmissionPaidSource owner;
    private final ReadFence fence;
    private final ObservationBudget budget;

    private Preparation(
        AccountGameplayAdmissionPaidSource owner, ReadFence fence, ObservationBudget budget) {
      this.owner = owner;
      this.fence = Objects.requireNonNull(fence);
      this.budget = budget;
    }
  }

  static final class Observation {
    private final Preparation preparation;
    private final StripeHostingSubscriptionObserver.Result result;

    private Observation(Preparation preparation, StripeHostingSubscriptionObserver.Result result) {
      this.preparation = preparation;
      this.result = Objects.requireNonNull(result);
    }
  }
}
