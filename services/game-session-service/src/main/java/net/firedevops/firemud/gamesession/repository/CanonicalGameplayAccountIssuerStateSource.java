package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import io.grpc.Deadline;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ReadRequest;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerAdmissionBarrierRedisOwner.BudgetedCurrentIssuerStateSource;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerState;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerLayoutBootstrapIntent.AccountIssuerSourceCheckpoint;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerMemberV2Value.Incarnation;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Joins an authenticated Account read with independently qualified current issuer Redis evidence.
 */
final class CanonicalGameplayAccountIssuerStateSource implements BudgetedCurrentIssuerStateSource {
  private final AccountIssuerAuthoritySourceClient account;
  private final ReadRequest request;
  private final ProtectedIssuerRedisSource protectedRedis;
  private final Duration standaloneObservationBudget;

  CanonicalGameplayAccountIssuerStateSource(
      AccountIssuerAuthoritySourceClient account,
      ReadRequest request,
      ProtectedIssuerRedisSource protectedRedis) {
    this(account, request, protectedRedis, Duration.ofSeconds(5));
  }

  CanonicalGameplayAccountIssuerStateSource(
      AccountIssuerAuthoritySourceClient account,
      ReadRequest request,
      ProtectedIssuerRedisSource protectedRedis,
      Duration standaloneObservationBudget) {
    this.account = Objects.requireNonNull(account, "Account issuer client required");
    this.request = Objects.requireNonNull(request, "Issuer read request required");
    this.protectedRedis =
        Objects.requireNonNull(protectedRedis, "Qualified issuer Redis source required");
    this.standaloneObservationBudget = Objects.requireNonNull(standaloneObservationBudget);
    if (standaloneObservationBudget.isZero()
        || standaloneObservationBudget.isNegative()
        || standaloneObservationBudget.compareTo(Duration.ofSeconds(30)) > 0) {
      throw new IllegalArgumentException("A bounded issuer observation budget is required");
    }
  }

  UUID requestId() {
    return request.reconciliationOperationId();
  }

  @Override
  public CurrentIssuerState readFreshCurrentState(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Current issuer state requires independent source reads");
    }
    Context context = Context.current();
    Deadline standalone =
        Deadline.after(standaloneObservationBudget.toNanos(), TimeUnit.NANOSECONDS);
    Deadline caller = context.getDeadline();
    Deadline deadline =
        budget != null
            ? budget.operationDeadline()
            : caller == null ? standalone : standalone.minimum(caller);

    requireActive(budget, context, deadline);
    Incarnation before = readProtectedRedis(deadline, budget);
    if (before == null) throw new IllegalStateException("Issuer Redis incarnation is unavailable");
    requireActive(budget, context, deadline);
    Deadline accountDeadline =
        budget == null ? deadline.minimum(Deadline.after(5, TimeUnit.SECONDS)) : deadline;
    var evidence = account.read(request, accountDeadline);
    requireActive(budget, context, deadline);
    if (!before.equals(readProtectedRedis(deadline, budget))) {
      throw new IllegalStateException("Issuer Redis incarnation changed during Account read");
    }
    requireActive(budget, context, deadline);
    byte[] checkpoint = evidence.canonicalProjectionUtf8();
    byte[] event = evidence.sourceEventBytes().orElse(null);
    return new CurrentIssuerState(
        new AccountIssuerSourceCheckpoint(
            evidence.issuerId(),
            new BigInteger(evidence.issuerAuthGeneration()),
            checkpoint,
            CanonicalGameplayIssuerMemberV2Codec.sha256(checkpoint),
            event,
            event == null ? null : CanonicalGameplayIssuerMemberV2Codec.sha256(event)),
        before);
  }

  private Incarnation readProtectedRedis(
      Deadline deadline, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return protectedRedis instanceof BudgetedProtectedIssuerRedisSource bounded
        ? bounded.readCurrent(request.issuerId(), deadline, budget)
        : protectedRedis.readCurrent(request.issuerId(), deadline);
  }

  /** A source whose own reads stay inside the caller's bounded operation when there is one. */
  @FunctionalInterface
  interface BudgetedProtectedIssuerRedisSource extends ProtectedIssuerRedisSource {
    Incarnation readCurrent(
        String issuerId,
        Deadline deadline,
        CanonicalGameplayOriginalNewCapacityExecutionBudget budget);

    @Override
    default Incarnation readCurrent(String issuerId, Deadline deadline) {
      return readCurrent(issuerId, deadline, null);
    }
  }

  /** Supplies an independently verified current Redis observation for the exact issuer scope. */
  @FunctionalInterface
  interface ProtectedIssuerRedisSource {
    Incarnation readCurrent(String issuerId, Deadline deadline);
  }

  private static void requireActive(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Context context,
      Deadline deadline) {
    if (budget != null) budget.check();
    if (context.isCancelled() || deadline.isExpired()) {
      throw new IllegalStateException("Current issuer observation deadline is unavailable");
    }
  }
}
