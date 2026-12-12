package net.firedevops.firemud.accountservice.service.auth;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Facts;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Generation;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.SettlementClaim;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Decision;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Permit;
import org.jooq.exception.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Single-generation SQL custody for the explicitly held Account-global receiving owner. */
public final class AccountCredentialAdmissionCoordinator {
  private static final long MAX_LEASE_MILLIS = 120_000;
  private final AccountCredentialAbuseService abuse;
  private final AccountCredentialAdmissionReservationRepository repository;
  private final RetainedFailureSettlement retained;
  private final TransactionTemplate transaction;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Injected accounting owners are shared collaborators, not copied state.")
  public AccountCredentialAdmissionCoordinator(
      AccountCredentialAbuseService abuse,
      AccountCredentialAdmissionReservationRepository repository,
      RetainedFailureSettlement retained,
      PlatformTransactionManager transactions) {
    this.abuse = Objects.requireNonNull(abuse);
    this.repository = Objects.requireNonNull(repository);
    this.retained = Objects.requireNonNull(retained);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(2);
  }

  public Admission admit(CredentialSourceContext source, String presented) {
    requireOutsideSql();
    var prepared = abuse.prepare(source, presented);
    if (prepared == null) throw AccountCredentialAbuseRefusal.unavailable();
    var settlement = AccountCredentialAbuseSettlement.capture(prepared);
    var generation =
        new Generation(settlement.scope(), settlement.keyId(), settlement.windowMillis());
    String candidate = settlement.opaqueCandidate();
    long budgetMillis =
        Math.min(
            MAX_LEASE_MILLIS, Math.max(1_000, prepared.policy().maximumSignalSkew().toMillis()));
    var facts =
        new Facts(
            settlement.windowStartMillis(),
            settlement.buckets().expiryEpochMillis(),
            settlement.encode());
    UUID token = UUID.randomUUID();
    try {
      if (!claim(generation, candidate, token, budgetMillis, facts)) {
        if (!resolveOneDebt(generation, candidate, budgetMillis)
            || !claim(generation, candidate, token, budgetMillis, facts)) {
          throw AccountCredentialAbuseRefusal.from(
              new Decision(Outcome.RETRY_LATER, prepared.policy().unavailableRetry(), null));
        }
      }
      var decision = abuse.admitPrepared(prepared);
      if (decision.outcome() != Outcome.ADMITTED) {
        releaseUnused(generation, candidate, token);
        throw AccountCredentialAbuseRefusal.from(decision);
      }
      return new Admission(generation, candidate, token, budgetMillis, decision.permit());
    } catch (AccountCredentialAbuseRefusal refusal) {
      throw refusal;
    } catch (DataAccessException unavailable) {
      if ("55P03".equals(unavailable.sqlState())) {
        throw AccountCredentialAbuseRefusal.from(
            new Decision(Outcome.RETRY_LATER, prepared.policy().unavailableRetry(), null));
      }
      throw AccountCredentialAbuseRefusal.unavailable();
    } catch (RuntimeException unavailable) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
  }

  /** Lock first in the existing writable SQL transaction, before any primary credential check. */
  public void lockVerification(Admission admission) {
    if (admission == null) throw AccountCredentialAbuseRefusal.unavailable();
    try {
      if (repository.lockForVerification(
          admission.generation, admission.candidate, admission.token)) {
        return;
      }
    } catch (DataAccessException unavailable) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
    throw new VerificationReservationNotCurrent();
  }

  /** The exact repository check was definitive and no primary verification has started. */
  public static final class VerificationReservationNotCurrent extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** Retire an exact known non-failure in the writable verification transaction. */
  public void completeVerificationWithoutFailure(Admission admission) {
    try {
      if (repository.releaseKnownNonFailure(
          admission.generation, admission.candidate, admission.token)) {
        return;
      }
    } catch (DataAccessException unavailable) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
    throw AccountCredentialAbuseRefusal.unavailable();
  }

  /** Failure acknowledgement is explicitly outside the local SQL/account transaction. */
  public void recordFailure(Admission admission) {
    requireOutsideSql();
    UUID settler = UUID.randomUUID();
    try {
      var claimed =
          transaction.execute(unused ->
              repository.claimSettlement(
                  admission.generation,
                  admission.candidate,
                  admission.token,
                  settler,
                  admission.budgetMillis));
      if (claimed == null || !claimed.firstSend())
        throw AccountCredentialAbuseRefusal.unavailable();
      var exact = verifySettlement(admission.generation, admission.candidate, claimed);
      // The durable first-send authorizes accounting only, not verification under an expired
      // policy.
      if (!retained.settle(exact)
          || !releaseSettled(admission.generation, admission.candidate, settler)) {
        throw AccountCredentialAbuseRefusal.unavailable();
      }
    } catch (RuntimeException unavailable) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
  }

  private boolean resolveOneDebt(Generation generation, String requested, long budgetMillis) {
    UUID settler = UUID.randomUUID();
    var claim =
        transaction.execute(unused ->
            repository.claimSettlement(generation, requested, null, settler, budgetMillis));
    if (claim == null) {
      claim =
          transaction.execute(
              unused -> repository.claimOldestExpired(generation, settler, budgetMillis));
    }
    if (claim == null) return false;
    String candidate = claim.opaqueCandidate();
    Facts facts = claim.facts();
    var exact = verifySettlement(generation, candidate, claim);
    // An expired SETTLING lease never proves the previous send did not happen.
    if (claim.firstSend() && retained.settle(exact)) {
      return releaseSettled(generation, candidate, settler);
    }
    var window = abuse.observeRetainedWindow(exact);
    if (window.isEmpty()) throw AccountCredentialAbuseRefusal.unavailable();
    if (window.getAsLong() < facts.bucketExpiryMillis()) return false;
    return Boolean.TRUE.equals(
        transaction.execute(unused ->
            repository.releaseWithVerifiedWindow(
                generation, candidate, settler, window.getAsLong())));
  }

  private static AccountCredentialAbuseSettlement verifySettlement(
      Generation generation, String candidate, SettlementClaim claim) {
    var facts = claim.facts();
    var exact = AccountCredentialAbuseSettlement.decode(facts.settlementJson());
    if (!claim.opaqueCandidate().equals(candidate)
        || !exact.opaqueCandidate().equals(candidate)
        || !exact.scope().equals(generation.scope())
        || !exact.keyId().equals(generation.keyId())
        || exact.windowMillis() != generation.windowMillis()
        || exact.windowStartMillis() != facts.windowStartMillis()
        || exact.buckets().expiryEpochMillis() != facts.bucketExpiryMillis())
      throw AccountCredentialAbuseRefusal.unavailable();
    return exact;
  }

  private boolean claim(
      Generation generation, String candidate, UUID token, long budget, Facts facts) {
    return Boolean.TRUE.equals(
        transaction.execute(unused -> {
          if (!repository.isPinned(generation)) throw AccountCredentialAbuseRefusal.unavailable();
          return repository.tryClaim(generation, candidate, token, budget, facts);
        }));
  }

  private void releaseUnused(Generation generation, String candidate, UUID token) {
    if (!Boolean.TRUE.equals(
        transaction.execute(
            unused -> repository.releaseKnownNonFailure(generation, candidate, token)))) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
  }

  private boolean releaseSettled(Generation generation, String candidate, UUID settler) {
    return Boolean.TRUE.equals(
        transaction.execute(unused -> repository.releaseSettled(generation, candidate, settler)));
  }

  private static void requireOutsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Credential admission cannot hold owner SQL across Redis work");
    }
  }

  @FunctionalInterface
  public interface RetainedFailureSettlement {
    /** One allowed attempt; false does not authorize another send. */
    boolean settle(AccountCredentialAbuseSettlement facts);
  }

  public record Admission(
      Generation generation, String candidate, UUID token, long budgetMillis, Permit permit) {
    @Override
    public String toString() {
      return "AccountCredentialAdmission[redacted]";
    }
  }
}
