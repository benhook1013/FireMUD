package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationHistoricalReadClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidenceReadClient;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.worldmanagement.client.GameSessionCanonicalInitialAdmissionOwnerClient;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class WorldAuthoredRuntimeManualFactoryTest {
  @Test
  void explicitCompositionDoesNotContactOwnersOrRegisterAnInstallation() {
    var dsl = mock(DSLContext.class);
    var tx = mock(PlatformTransactionManager.class);
    var topologies = mock(WorldCanonicalFrozenTopologyRepository.class);
    var registry = mock(WorldRuntimeInstallationRegistry.class);
    var clients = clients();
    var components =
        WorldAuthoredRuntimeManualFactory.create(
            "test", dsl, tx, Duration.ofSeconds(2), topologies, registry, clients);
    assertThat(components.authoredSource()).isNotNull();
    assertThat(components.versionIdentity()).isNotNull();
    assertThat(components.preparation()).isNotNull();
    assertThat(components.preparationTerminal()).isNotNull();
    assertThat(components.protectedActivation()).isNotNull();
    assertThat(components.activationTerminal()).isNotNull();
    assertThat(components.lifecycle()).isNotNull();
    assertThat(components.initialHold()).isNotNull();
    assertThat(components.holdOwner()).isNotNull();
    verifyNoInteractions(
        dsl,
        tx,
        topologies,
        registry,
        clients.authoredSource(),
        clients.versionState(),
        clients.launchDescriptor(),
        clients.gameSessionLaunch(),
        clients.accountParticipation(),
        clients.historicalParticipation(),
        clients.historicalGameSession(),
        clients.activationProtection(),
        clients.initialAdmissionOwner());
  }

  @Test
  void requiresExplicitInstallationAndAuthenticatedClientInputs() {
    var dsl = mock(DSLContext.class);
    var tx = mock(PlatformTransactionManager.class);
    var topologies = mock(WorldCanonicalFrozenTopologyRepository.class);
    var registry = mock(WorldRuntimeInstallationRegistry.class);
    var clients = clients();
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.create(
                "test", dsl, tx, Duration.ofSeconds(2), topologies, null, clients))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.create(
                "test", dsl, tx, Duration.ofSeconds(2), topologies, registry, null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.create(
                "not/namespaced", dsl, tx, Duration.ofSeconds(2), topologies, registry, clients))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new WorldAuthoredRuntimeManualFactory.OwnerClients(
                clients.authoredSource(),
                clients.versionState(),
                clients.launchDescriptor(),
                clients.gameSessionLaunch(),
                null,
                clients.historicalParticipation(),
                clients.historicalGameSession(),
                clients.activationProtection(),
                clients.initialAdmissionOwner()))
        .isInstanceOf(NullPointerException.class);
    verifyNoInteractions(dsl, tx, topologies, registry);
  }

  @Test
  void firstWalkCompositionRequiresBothRealSettlementDependenciesAndDedicatedNamespace() {
    var dsl = mock(DSLContext.class);
    var tx = mock(PlatformTransactionManager.class);
    var topologies = mock(WorldCanonicalFrozenTopologyRepository.class);
    var registry =
        new WorldFirstWalkInstallationRegistry(
            dsl, tx, "playable-dev", WorldFirstWalkInstallationFixture.INSTALLATION);
    var clients = clients();
    var participation = mock(AccountStartSessionWorldParticipationSettlementClient.class);
    var activation = mock(AccountStartSessionActivationProtectionSettlementClient.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.createFirstWalk(
                "dev",
                dsl,
                tx,
                Duration.ofSeconds(2),
                topologies,
                registry,
                clients,
                participation,
                activation))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.createFirstWalk(
                "playable-dev",
                dsl,
                tx,
                Duration.ofSeconds(2),
                topologies,
                registry,
                clients,
                null,
                activation))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.createFirstWalk(
                "playable-dev",
                dsl,
                tx,
                Duration.ofSeconds(2),
                topologies,
                registry,
                clients,
                participation,
                null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() ->
            WorldAuthoredRuntimeManualFactory.createFirstWalk(
                "playable-dev",
                dsl,
                tx,
                Duration.ofSeconds(2),
                topologies,
                null,
                clients,
                participation,
                activation))
        .isInstanceOf(NullPointerException.class);
    var ordinary =
        WorldAuthoredRuntimeManualFactory.createFirstWalk(
            "playable-dev",
            dsl,
            tx,
            Duration.ofSeconds(2),
            topologies,
            registry,
            clients,
            participation,
            activation);
    assertThat(ordinary.preparationTerminal()).isNotNull();
    assertThat(ordinary.activationTerminal()).isNotNull();
    verifyNoInteractions(dsl, tx, topologies, participation, activation);
  }

  private static WorldAuthoredRuntimeManualFactory.OwnerClients clients() {
    return new WorldAuthoredRuntimeManualFactory.OwnerClients(
        mock(AuthoredWorldSourceClient.class),
        mock(AuthoredWorldVersionStateClient.class),
        mock(AuthoredWorldLaunchDescriptorClient.class),
        mock(CanonicalGameInstanceLaunchAssociationClient.class),
        mock(AccountStartSessionWorldParticipationAcquisitionClient.class),
        mock(AccountStartSessionWorldParticipationHistoricalReadClient.class),
        mock(HistoricalOriginalStartSessionOwnerEvidenceReadClient.class),
        mock(AccountStartSessionActivationProtectionAcquisitionClient.class),
        mock(GameSessionCanonicalInitialAdmissionOwnerClient.class));
  }
}
