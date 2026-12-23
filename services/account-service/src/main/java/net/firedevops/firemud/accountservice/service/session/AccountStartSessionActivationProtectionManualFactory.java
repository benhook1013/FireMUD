package net.firedevops.firemud.accountservice.service.session;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionActivationProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldOriginalAttemptEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldParticipationRepository;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.GrpcOriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionActivationTerminalReadClient;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit, unregistered composition of the two original activation-protection receivers. */
public final class AccountStartSessionActivationProtectionManualFactory {
  private AccountStartSessionActivationProtectionManualFactory() {}

  /**
   * Composes acquisition and settlement against the same Account protection store and namespace.
   * The caller owns the lifecycle of the three explicit, file-backed mTLS clients. This creates
   * neither a listener nor a production binding: transport registration additionally requires the
   * closed per-method preparse byte policy and verified peer identity interceptor.
   */
  public static Receivers createUnregisteredReceivers(
      AccountStartSessionOperatorAuthorizationService issuer,
      AccountStartSessionWorldParticipationRepository participationRepository,
      AccountStartSessionWorldOriginalAttemptEvidenceRepository attemptRepository,
      AccountStartSessionActivationProtectionRepository protectionRepository,
      CanonicalGameInstanceLaunchAssociationClient launchClient,
      GrpcOriginalStartSessionCurrentAttemptClient currentAttemptClient,
      GrpcWorldOriginalStartSessionActivationTerminalReadClient worldTerminalClient,
      PlatformTransactionManager transactionManager,
      String workloadNamespace) {
    var acquisition =
        new AccountStartSessionActivationProtectionAcquisitionService(
            issuer,
            participationRepository,
            attemptRepository,
            protectionRepository,
            launchClient,
            currentAttemptClient,
            transactionManager,
            workloadNamespace);
    var settlement =
        new AccountStartSessionActivationProtectionSettlementService(
            protectionRepository, worldTerminalClient, transactionManager, workloadNamespace);
    return new Receivers(
        new AccountStartSessionActivationProtectionAcquisitionGrpcService(
            acquisition, workloadNamespace),
        new AccountStartSessionActivationProtectionSettlementGrpcService(
            settlement, workloadNamespace));
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Hands the caller the composed receivers, which cannot be copied.")
  public static final class Receivers {
    private final AccountStartSessionActivationProtectionAcquisitionGrpcService acquisition;
    private final AccountStartSessionActivationProtectionSettlementGrpcService settlement;

    private Receivers(
        AccountStartSessionActivationProtectionAcquisitionGrpcService acquisition,
        AccountStartSessionActivationProtectionSettlementGrpcService settlement) {
      this.acquisition = acquisition;
      this.settlement = settlement;
    }

    public AccountStartSessionActivationProtectionAcquisitionGrpcService acquisition() {
      return acquisition;
    }

    public AccountStartSessionActivationProtectionSettlementGrpcService settlement() {
      return settlement;
    }
  }
}
