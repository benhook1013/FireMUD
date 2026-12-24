package net.firedevops.firemud.common.account.startsession;

/** Game Session boundary for settling one exact Account admission protection. */
@FunctionalInterface
public interface AccountStartSessionAdmissionProtectionSettlementClient {
  /**
   * Asks Account to read the Game Session terminal itself and settle, or replay, one protection.
   */
  AccountStartSessionAdmissionProtectionSettlementEvidence settle(
      AccountStartSessionAdmissionProtectionSettlementInput input);
}
