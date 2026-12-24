package net.firedevops.firemud.gamesession.service.impl;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamesession.repository.AccountInitialAdmissionProtectionBindingRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalAdmissionPointerRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerEventRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.service.AccountInitialAdmissionSettlementReadService;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Game Session's own evidence that World, Account and Game Design read back while one ordinary
 * launch runs. Each existing receiver keeps its exact peer and original-operation checks.
 */
public final class OrdinaryDevLaunchReadRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevLaunchReadRegistration() {}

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
      GameSessionStartSessionOperatorAttemptRepository attempts) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    Objects.requireNonNull(attempts);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GAME_SESSION_FIRST_WALK_LAUNCH_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        services(dsl, transactions, attempts));
  }

  static List<ServerServiceDefinition> services(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameSessionStartSessionOperatorAttemptRepository attempts) {
    var launches = new CanonicalGameInstanceLaunchAssociationRepository(dsl, NAMESPACE);
    var catalogs = new GameSessionCanonicalRealmCatalogRepository(dsl);
    var admissions =
        new CanonicalInitialAdmissionRepository(
            dsl,
            catalogs,
            new GameSessionCanonicalAdmissionPointerRepository(
                dsl, catalogs, new GameplayAdmissionPointerEventRepository(dsl)));
    var launchRead = new CanonicalGameInstanceLaunchAssociationReadGrpcService(launches, NAMESPACE);
    return List.of(
        new HistoricalOriginalStartSessionOwnerEvidenceReadGrpcService(launches, NAMESPACE)
            .bindService(),
        new OriginalStartSessionCurrentAttemptReadGrpcService(attempts, transactions, NAMESPACE)
            .bindService(),
        // Only the two original-operation reads, never the control-plane mutations.
        ServerServiceDefinition.builder(GameSessionControlPlaneServiceGrpc.SERVICE_NAME)
            .addMethod(
                GameSessionControlPlaneServiceGrpc
                    .getGetCanonicalGameInstanceLaunchAssociationMethod(),
                ServerCalls.asyncUnaryCall(launchRead::getCanonicalGameInstanceLaunchAssociation))
            .addMethod(
                GameSessionControlPlaneServiceGrpc.getVerifyPendingWorldLaunchReadMethod(),
                ServerCalls.asyncUnaryCall(launchRead::verifyPendingWorldLaunchRead))
            .build(),
        new CanonicalInitialAdmissionOwnerReadGrpcService(
                admissions, new CanonicalInitialAdmissionOwnerReadWorkloadGuard(NAMESPACE))
            .bindService(),
        new AccountInitialAdmissionSettlementReadGrpcService(
                new AccountInitialAdmissionSettlementReadService(
                    new AccountInitialAdmissionProtectionBindingRepository(dsl),
                    attempts,
                    admissions,
                    NAMESPACE),
                NAMESPACE)
            .bindService(),
        new FirstWalkLaunchReceiptReadGrpcService(
                new OrdinaryFirstWalkLaunchRepository(dsl, attempts, transactions))
            .bindService());
  }
}
