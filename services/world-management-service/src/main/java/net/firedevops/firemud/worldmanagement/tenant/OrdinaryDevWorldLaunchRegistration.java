package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.time.Duration;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * World's side of one ordinary launch in {@code playable-dev}: preparation, protected activation,
 * their terminals for Account, and the first-admission hold. Every effect is bound to the original
 * StartSession operation and the current first-walk registration; no fixture read is served.
 */
public final class OrdinaryDevWorldLaunchRegistration {
  private static final String NAMESPACE = WorldFirstWalkInstallationArtifact.NAMESPACE;

  private OrdinaryDevWorldLaunchRegistration() {}

  /** The private listener. The caller starts and stops it, and owns the initialized clients. */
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
      Duration preparationTimeout,
      WorldCanonicalFrozenTopologyRepository frozenTopologies,
      WorldFirstWalkInstallationRegistry registry,
      WorldAuthoredRuntimeManualFactory.OwnerClients clients,
      AccountStartSessionWorldParticipationSettlementClient preparationSettlement,
      AccountStartSessionActivationProtectionSettlementClient activationSettlement) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD_FIRST_WALK_LAUNCH,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        services(
            WorldAuthoredRuntimeManualFactory.createFirstWalk(
                NAMESPACE,
                dsl,
                transactions,
                preparationTimeout,
                frozenTopologies,
                registry,
                clients,
                preparationSettlement,
                activationSettlement)));
  }

  private static List<ServerServiceDefinition> services(
      WorldAuthoredRuntimeManualFactory.Components world) {
    return List.of(
        world.preparation().bindService(),
        world.preparationTerminal().bindService(),
        world.protectedActivation().bindService(),
        world.activationTerminal().bindService(),
        // Only the authored lifecycle read, never the run-owned fixture's start room.
        ServerServiceDefinition.builder(WorldCanonicalInstanceLifecycleReadServiceGrpc.SERVICE_NAME)
            .addMethod(
                WorldCanonicalInstanceLifecycleReadServiceGrpc
                    .getReadWorldCanonicalInstanceLifecycleMethod(),
                ServerCalls.asyncUnaryCall(world.lifecycle()::readWorldCanonicalInstanceLifecycle))
            .build(),
        world.initialHold().bindService());
  }
}
