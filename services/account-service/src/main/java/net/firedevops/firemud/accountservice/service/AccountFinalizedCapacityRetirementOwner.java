package net.firedevops.firemud.accountservice.service;

import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.unavailable;

import java.time.Clock;
import java.util.Objects;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker.Disposition;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker.ExecutionReadClient;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker.NoCommitAction;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;

/**
 * Accepts one authenticated Game Session terminal receipt. A reservation that is still held is
 * first finalized from the exact Game Session FINAL readback; the receipt never finalizes it.
 */
public final class AccountFinalizedCapacityRetirementOwner {
  private final AccountTenantCapacityOwner capacity;
  private final AccountTenantCapacityRecoveryWorker recovery;
  private final ExecutionReadClient finalReads;
  private final Clock clock;

  public AccountFinalizedCapacityRetirementOwner(
      AccountTenantCapacityOwner capacity,
      AccountTenantCapacityRecoveryWorker recovery,
      ExecutionReadClient finalReads,
      Clock clock) {
    this.capacity = Objects.requireNonNull(capacity);
    this.recovery = Objects.requireNonNull(recovery);
    this.finalReads = Objects.requireNonNull(finalReads);
    this.clock = Objects.requireNonNull(clock);
  }

  public void retire(FinalizedCapacityTerminalReceipt receipt, String authenticatedCaller) {
    var request = receipt.execution().request();
    var retained = capacity.readRetainedAdmissionReservation(request, authenticatedCaller);
    if (retained.state() == State.RESERVED) {
      // An unavailable FINAL must not spend one of the reservation's bounded recovery
      // observations, because exhausting them quarantines the hold.
      var deadline =
          clock.instant().plusSeconds(AccountCapacityOriginContinuation.OBSERVATION_SECONDS);
      if (finalReads.readExact(request, retained, deadline).disposition() != Disposition.COMMITTED)
        throw unavailable();
      retained = recovery.reconcile(request, NoCommitAction.RETAIN_FOR_REARM);
    }
    if (retained.state() != State.FINALIZED) throw unavailable();
    capacity.retireFinalized(receipt, authenticatedCaller);
  }
}
