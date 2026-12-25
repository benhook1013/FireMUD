package net.firedevops.firemud.worldmanagement.tenant;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.util.Objects;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationHistoricalReadClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidenceReadClient;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.worldmanagement.client.GameSessionCanonicalInitialAdmissionOwnerClient;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit authored World owner composition. Constructs no listener, registration, installation
 * source, or deployment authority. The caller must supply the authenticated current owner clients
 * and installation registry; the owning operations retain their own transaction and receipt gates.
 */
public final class WorldAuthoredRuntimeManualFactory {
  private WorldAuthoredRuntimeManualFactory() {}

  /** Caller-owned clients must be bound to the same exact deployment namespace. */
  public record OwnerClients(
      AuthoredWorldSourceClient authoredSource,
      AuthoredWorldVersionStateClient versionState,
      AuthoredWorldLaunchDescriptorClient launchDescriptor,
      CanonicalGameInstanceLaunchAssociationClient gameSessionLaunch,
      AccountStartSessionWorldParticipationAcquisitionClient accountParticipation,
      AccountStartSessionWorldParticipationHistoricalReadClient historicalParticipation,
      HistoricalOriginalStartSessionOwnerEvidenceReadClient historicalGameSession,
      AccountStartSessionActivationProtectionAcquisitionClient activationProtection,
      GameSessionCanonicalInitialAdmissionOwnerClient initialAdmissionOwner) {
    public OwnerClients {
      Objects.requireNonNull(authoredSource, "authoredSource");
      Objects.requireNonNull(versionState, "versionState");
      Objects.requireNonNull(launchDescriptor, "launchDescriptor");
      Objects.requireNonNull(gameSessionLaunch, "gameSessionLaunch");
      Objects.requireNonNull(accountParticipation, "accountParticipation");
      Objects.requireNonNull(historicalParticipation, "historicalParticipation");
      Objects.requireNonNull(historicalGameSession, "historicalGameSession");
      Objects.requireNonNull(activationProtection, "activationProtection");
      Objects.requireNonNull(initialAdmissionOwner, "initialAdmissionOwner");
    }
  }

  /** Explicitly constructed adapters; none is discovered or bound by Spring. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Hands the caller the composed service owners, which cannot be copied.")
  public record Components(
      WorldAuthoredSourceIntakeGrpcService authoredSource,
      WorldAuthoredVersionIdentityGrpcService versionIdentity,
      WorldCanonicalInstancePreparationGrpcService preparation,
      WorldStartSessionExecutionTerminalReadGrpcService preparationTerminal,
      WorldOriginalStartSessionProtectedActivationGrpcService protectedActivation,
      WorldOriginalStartSessionActivationTerminalReadGrpcService activationTerminal,
      WorldCanonicalInstanceLifecycleReadGrpcService lifecycle,
      WorldCanonicalInitialAdmissionHoldGrpcService initialHold,
      WorldCanonicalInitialAdmissionHoldOwner holdOwner) {}

  public static Components create(
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Duration preparationTimeout,
      WorldCanonicalFrozenTopologyRepository frozenTopologies,
      WorldRuntimeInstallationRegistry installationRegistry,
      OwnerClients clients) {
    return compose(
        namespace,
        dsl,
        transactions,
        preparationTimeout,
        frozenTopologies,
        Objects.requireNonNull(installationRegistry, "installationRegistry"),
        null,
        clients,
        null,
        null);
  }

  /**
   * The same owners under the first-walk registration. Every fresh World effect checks that
   * registration, and none of them accepts a complete installation instead. World settles Account's
   * original participation after a committed preparation, and the activation protection after a
   * committed activation, so the next launch step finds both closed.
   */
  public static Components createFirstWalk(
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Duration preparationTimeout,
      WorldCanonicalFrozenTopologyRepository frozenTopologies,
      WorldFirstWalkInstallationRegistry firstWalkRegistry,
      OwnerClients clients,
      AccountStartSessionWorldParticipationSettlementClient preparationSettlement,
      AccountStartSessionActivationProtectionSettlementClient activationSettlement) {
    if (!WorldFirstWalkInstallationArtifact.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("First-walk World exists only in playable-dev");
    }
    return compose(
        namespace,
        dsl,
        transactions,
        preparationTimeout,
        frozenTopologies,
        null,
        Objects.requireNonNull(firstWalkRegistry, "firstWalkRegistry"),
        clients,
        Objects.requireNonNull(preparationSettlement, "preparationSettlement"),
        Objects.requireNonNull(activationSettlement, "activationSettlement"));
  }

  private static Components compose(
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Duration preparationTimeout,
      WorldCanonicalFrozenTopologyRepository frozenTopologies,
      WorldRuntimeInstallationRegistry installationRegistry,
      WorldFirstWalkInstallationRegistry firstWalkRegistry,
      OwnerClients clients,
      AccountStartSessionWorldParticipationSettlementClient preparationSettlement,
      AccountStartSessionActivationProtectionSettlementClient activationSettlement) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Canonical World namespace required");
    }
    Objects.requireNonNull(dsl, "dsl");
    Objects.requireNonNull(transactions, "transactions");
    Objects.requireNonNull(preparationTimeout, "preparationTimeout");
    Objects.requireNonNull(frozenTopologies, "frozenTopologies");
    Objects.requireNonNull(clients, "clients");

    var sourceIntakes = new WorldAuthoredSourceIntakeRepository(dsl);
    var versionIdentities = new WorldAuthoredVersionIdentityRepository(dsl);
    var launchBindings = new WorldCompleteLaunchBindingRepository(dsl);
    var associations =
        new WorldCanonicalInstanceAssociationRepository(
            dsl, launchBindings, sourceIntakes, versionIdentities);
    var lifecycle =
        new WorldCanonicalInstanceLifecycleReadRepository(dsl, transactions, associations);
    var source =
        new WorldAuthoredSourceIntakeService(
            clients.authoredSource(), sourceIntakes, transactions, namespace);
    var versions =
        new WorldAuthoredVersionIdentityService(
            clients.versionState(), versionIdentities, sourceIntakes, transactions, namespace);
    var completeLaunch =
        new WorldCompleteLaunchBindingService(
            clients.launchDescriptor(),
            launchBindings,
            sourceIntakes,
            transactions,
            namespace,
            clients.versionState(),
            clients.gameSessionLaunch());
    var assembly =
        new WorldCanonicalInstancePreparationAssemblyService(
            namespace,
            launchBindings,
            sourceIntakes,
            versionIdentities,
            frozenTopologies,
            clients.gameSessionLaunch(),
            clients.launchDescriptor());
    var preparation =
        new WorldCanonicalInstancePreparationRepository(
            dsl, transactions, associations, frozenTopologies, preparationTimeout);
    var participation =
        new WorldStartSessionAccountParticipationVerifier(
            namespace, clients.accountParticipation());
    var recovery =
        new WorldCanonicalInstanceOriginalOperationRecoveryVerifier(
            clients.historicalParticipation(), clients.historicalGameSession());
    var preparationOwner =
        firstWalkRegistry != null
            ? new WorldCanonicalInstancePreparationService(
                preparation, participation, recovery, firstWalkRegistry, preparationSettlement)
            : new WorldCanonicalInstancePreparationService(
                preparation, participation, recovery, installationRegistry);
    var activation = new WorldCanonicalInstanceActivationRepository(dsl, transactions, lifecycle);
    var activationOwner =
        firstWalkRegistry != null
            ? new WorldCanonicalInstanceActivationService(activation, firstWalkRegistry)
            : new WorldCanonicalInstanceActivationService(activation, installationRegistry);
    var protectedActivation =
        new WorldOriginalStartSessionProtectedActivationService(
            activation,
            activationOwner,
            clients.activationProtection(),
            namespace,
            activationSettlement);
    var holds =
        firstWalkRegistry != null
            ? WorldCanonicalInitialAdmissionHoldRepository.forFirstWalk(
                dsl,
                transactions,
                associations,
                lifecycle,
                new WorldFirstWalkConsumerGuard(firstWalkRegistry))
            : new WorldCanonicalInitialAdmissionHoldRepository(
                dsl, transactions, associations, lifecycle);
    var holdOwner =
        new WorldCanonicalInitialAdmissionHoldOwner(holds, clients.initialAdmissionOwner());
    return new Components(
        new WorldAuthoredSourceIntakeGrpcService(source, namespace),
        new WorldAuthoredVersionIdentityGrpcService(versions, namespace),
        new WorldCanonicalInstancePreparationGrpcService(
            completeLaunch, assembly, preparationOwner, preparation, lifecycle, namespace),
        new WorldStartSessionExecutionTerminalReadGrpcService(preparationOwner, namespace),
        new WorldOriginalStartSessionProtectedActivationGrpcService(protectedActivation, namespace),
        new WorldOriginalStartSessionActivationTerminalReadGrpcService(activationOwner, namespace),
        WorldCanonicalInstanceLifecycleReadGrpcService.authoredOnly(lifecycle, namespace),
        WorldCanonicalInitialAdmissionHoldGrpcService.forAuthored(
            holdOwner, associations, namespace),
        holdOwner);
  }
}
