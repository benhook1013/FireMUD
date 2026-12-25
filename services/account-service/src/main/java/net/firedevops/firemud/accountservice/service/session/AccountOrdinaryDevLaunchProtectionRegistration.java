package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionActivationProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionAdmissionProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldOriginalAttemptEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldParticipationRepository;
import net.firedevops.firemud.common.account.startsession.AccountInitialAdmissionSettlementReadClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.GrpcOriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionActivationTerminalReadClient;
import net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminalReadClient;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Account's World participation, activation and first-OPEN protections for one ordinary launch.
 * Each is held for the already redeemed original operation and released only by its owner's own
 * terminal; authorization and redemption are not served here.
 */
public final class AccountOrdinaryDevLaunchProtectionRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private AccountOrdinaryDevLaunchProtectionRegistration() {}

  /** Initialized, file-backed mutual-TLS clients that read back the other owners' evidence. */
  public record OwnerClients(
      CanonicalGameInstanceLaunchAssociationClient launches,
      GrpcOriginalStartSessionCurrentAttemptClient currentAttempts,
      AccountInitialAdmissionSettlementReadClient admissionTerminals,
      WorldStartSessionExecutionTerminalReadClient preparationTerminals,
      GrpcWorldOriginalStartSessionActivationTerminalReadClient activationTerminals) {
    public OwnerClients {
      Objects.requireNonNull(launches);
      Objects.requireNonNull(currentAttempts);
      Objects.requireNonNull(admissionTerminals);
      Objects.requireNonNull(preparationTerminals);
      Objects.requireNonNull(activationTerminals);
    }
  }

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      AccountStartSessionOperatorAuthorizationService issuer,
      OwnerClients clients) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        services(dsl, transactions, issuer, clients));
  }

  static List<ServerServiceDefinition> services(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      AccountStartSessionOperatorAuthorizationService issuer,
      OwnerClients clients) {
    var participations = new AccountStartSessionWorldParticipationRepository(dsl);
    var attempts = new AccountStartSessionWorldOriginalAttemptEvidenceRepository(dsl);
    var admissions = new AccountStartSessionAdmissionProtectionRepository(dsl);
    var activation =
        AccountStartSessionActivationProtectionManualFactory.createUnregisteredReceivers(
            issuer,
            participations,
            attempts,
            new AccountStartSessionActivationProtectionRepository(dsl),
            clients.launches(),
            clients.currentAttempts(),
            clients.activationTerminals(),
            transactions,
            NAMESPACE);
    return List.of(
        new AccountStartSessionWorldParticipationAcquisitionGrpcService(
                new AccountStartSessionWorldParticipationAcquisitionService(
                    issuer,
                    participations,
                    attempts,
                    clients.currentAttempts(),
                    transactions,
                    NAMESPACE),
                NAMESPACE)
            .bindService(),
        new AccountStartSessionWorldParticipationSettlementGrpcService(
                new AccountStartSessionWorldParticipationSettlementService(
                    participations, clients.preparationTerminals(), transactions, NAMESPACE),
                NAMESPACE)
            .bindService(),
        new AccountStartSessionWorldParticipationHistoricalReadGrpcService(
                new AccountStartSessionWorldParticipationHistoricalReadService(
                    participations, transactions, NAMESPACE),
                NAMESPACE)
            .bindService(),
        activation.acquisition().bindService(),
        activation.settlement().bindService(),
        AccountStartSessionAdmissionProtectionManualFactory.createUnregisteredReceiver(
                new AccountStartSessionAdmissionProtectionAcquisitionService(
                    issuer,
                    participations,
                    attempts,
                    admissions,
                    clients.currentAttempts(),
                    transactions,
                    NAMESPACE),
                NAMESPACE)
            .bindService(),
        new AccountStartSessionAdmissionProtectionSettlementGrpcService(
                new AccountStartSessionAdmissionProtectionSettlementService(
                    admissions, clients.admissionTerminals(), transactions, NAMESPACE),
                NAMESPACE)
            .bindService());
  }
}
