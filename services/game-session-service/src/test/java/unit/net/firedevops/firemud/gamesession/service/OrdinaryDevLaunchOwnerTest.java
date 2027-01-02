package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementClient;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldManifest;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadClient;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.common.world.CanonicalWorldInstancePreparationClient;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionProtectedActivationClient;
import net.firedevops.firemud.gamesession.client.GameDesignFreshTenantCreationClient;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.client.WorldCanonicalInitialAdmissionHoldClient;
import net.firedevops.firemud.gamesession.client.WorldItemSetupClient;
import net.firedevops.firemud.gamesession.repository.AccountInitialAdmissionProtectionBindingRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionIntentRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalStartingInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkCatalogPreparation;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository.Launch;
import net.firedevops.firemud.gamesession.service.impl.ProtectedCanonicalInitialAdmissionCoordinator;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Refusals and receipt readback; the cross-service proof covers the committed launch. */
class OrdinaryDevLaunchOwnerTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final UUID ATTEMPT = new UUID(0, 21);
  private static final UUID MUTATION = new UUID(0, 22);

  private final OrdinaryFirstWalkLaunchRequest request = request("first-walk");
  private final OrdinaryFirstWalkLaunchRepository launches =
      mock(OrdinaryFirstWalkLaunchRepository.class);
  private final OrdinaryDevLaunchOwner.Repositories repositories =
      new OrdinaryDevLaunchOwner.Repositories(
          launches,
          mock(GameSessionStartSessionOperatorAttemptRepository.class, Mockito.RETURNS_DEEP_STUBS),
          mock(GameSessionStartSessionTemplateAssociationRepository.class),
          mock(GameSessionStartSessionLaunchDescriptorContinuationService.class),
          mock(OrdinaryFirstWalkCatalogPreparation.class),
          mock(GameSessionCanonicalLaunchPreparationService.class),
          mock(GameSessionCanonicalStartingInstanceRepository.class),
          mock(CanonicalGameInstanceLaunchAssociationRepository.class),
          mock(CanonicalInitialAdmissionIntentRepository.class),
          mock(AccountInitialAdmissionProtectionBindingRepository.class),
          mock(ProtectedCanonicalInitialAdmissionCoordinator.class));
  private final OrdinaryDevLaunchOwner.Clients clients =
      new OrdinaryDevLaunchOwner.Clients(
          mock(AuthoredWorldSourceClient.class),
          mock(GameDesignFreshTenantCreationClient.class),
          mock(GameDesignPublishedRealmPolicyClient.class),
          mock(StartSessionTemplateAssociationReadClient.class),
          mock(GrpcFirstWalkIssuerCohortSourceClient.class),
          mock(CanonicalWorldInstancePreparationClient.class),
          mock(WorldOriginalStartSessionProtectedActivationClient.class),
          mock(WorldCanonicalInitialAdmissionHoldClient.class),
          mock(AccountStartSessionAdmissionProtectionSettlementClient.class),
          mock(WorldStartingItems.class));
  private final OrdinaryDevLaunchOwner owner =
      new OrdinaryDevLaunchOwner(
          "playable-dev", repositories, clients, mock(PlatformTransactionManager.class));

  @AfterEach
  void clearTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void fixedStartsUseThePreparedRoomsEvenWithoutPortableItemsOnTheGround() {
    var tenant = UUID.randomUUID();
    var instance = UUID.randomUUID();
    var version = UUID.randomUUID();
    var part = WorldContent.parse(WorldContentFixture.villageJson()).things();
    var design = mock(GameDesignPublishedRealmPolicyClient.class);
    var world = mock(CanonicalWorldInstancePreparationClient.class);
    var entity = mock(WorldItemSetupClient.class);
    var hall = WorldManifest.placeId(tenant, "room", "hall");
    var garden = WorldManifest.placeId(tenant, "room", "garden");
    var rooms = Map.of(hall, 11L, garden, 12L);
    when(design.readPublishedThings(tenant, version)).thenReturn(part);
    when(world.preparedRooms(tenant, instance, version))
        .thenReturn(Map.of(hall, 11L))
        .thenReturn(rooms);
    var starting = new WorldStartingItems(design, world, entity);
    assertThatThrownBy(() -> starting.place(tenant, instance, version))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(entity);
    starting.place(tenant, instance, version);
    var plan = WorldStartingItems.request(tenant, instance, version, part, rooms);
    verify(entity).setUp(plan);
    assertThat(plan.getGroundCount()).isZero();
    assertThat(plan.getPopulationRoomsMap()).isEqualTo(Map.of("hall", 11L, "garden", 12L));
    assertThat(plan.getPublishedPopulation().toByteArray()).containsExactly(part.canonicalBytes());
  }

  @Test
  void startingItemsRequireEveryPublishedStartingRoomInThePreparedInstance() {
    var tenant = UUID.randomUUID();
    var instance = UUID.randomUUID();
    var version = UUID.randomUUID();
    var things = WorldContentFixture.twoRoomsWithThings().things();
    var onlyGarden = Map.of(WorldManifest.placeId(tenant, "room", "garden"), 42L);
    assertThatThrownBy(
            () -> WorldStartingItems.request(tenant, instance, version, things, onlyGarden))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("World prepared no room for a published starting place");
  }

  @Test
  void existsOnlyWhenEnabledInPlayableDev() {
    assertThatThrownBy(() ->
            new OrdinaryDevLaunchOwner(
                "production", repositories, clients, mock(PlatformTransactionManager.class)))
        .isInstanceOf(IllegalArgumentException.class);
    for (var enabledNamespace : new Object[][] {{false, "playable-dev"}, {true, "production"}}) {
      var dsl = mock(DSLContext.class);
      var endpoints = new ServiceEndpointsProperties();
      assertThatThrownBy(() ->
              OrdinaryDevLaunchOwnerManualFactory.create(
                  (Boolean) enabledNamespace[0],
                  (String) enabledNamespace[1],
                  dsl,
                  mock(PlatformTransactionManager.class),
                  repositories.attempts(),
                  new OrdinaryDevLaunchOwnerManualFactory.Endpoints(
                      endpoints, endpoints, endpoints, endpoints, endpoints, endpoints),
                  new CommonGrpcClientProperties(),
                  new GrpcChannelFactory()))
          .isInstanceOf(IllegalArgumentException.class);
      verifyNoInteractions(dsl);
    }
  }

  @Test
  void refusesAnotherLaunchesClaimBeforeAnyWrite() {
    for (var claim :
        new AttemptClaim[] {
          claim("playable-dev", "first-walk-launch-" + new UUID(0, 99), ATTEMPT),
          claim("other-namespace", request.controlPlaneRequestId(), ATTEMPT)
        }) {
      assertThatThrownBy(() -> owner.launch(claim, request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("claim belongs to another launch");
    }
    verify(launches, never()).open(any(), any());

    var retained = launch(request, null);
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(retained));
    var replaced = claim("playable-dev", request.controlPlaneRequestId(), new UUID(0, 23));
    assertThatThrownBy(() -> owner.launch(replaced, request))
        .hasMessageContaining("claim belongs to another launch");
    verifyNoClientCalls();
  }

  @Test
  void refusesACallersTransactionAndAChangedRequest() {
    var retained = launch(request, null);
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(retained));
    assertThatThrownBy(() -> owner.continueRetained(request("another-walk")))
        .hasMessageContaining("different request");

    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> owner.continueRetained(request))
        .hasMessageContaining("owner transaction is already open");
    verifyNoClientCalls();
  }

  @Test
  void restartBeforeTheTemplatePinStaysReconciliationOnly() {
    assertThatThrownBy(() -> owner.continueRetained(request))
        .hasMessageContaining("no retained launch");

    var retained = launch(request, null);
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(retained));
    retainOriginalAttempt(retained);
    when(repositories.templates().readHistoricalPinnedAssociation(any(), any(), Mockito.anyLong()))
        .thenReturn(Optional.empty());
    assertThatThrownBy(() -> owner.continueRetained(request))
        .hasMessageContaining("reconciliation only");
    verifyNoClientCalls();
  }

  @Test
  void refusesARunOwnedFixtureAssociation() {
    var retained = launch(request, null);
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(retained));
    retainOriginalAttempt(retained);
    var pinned =
        mock(
            GameSessionStartSessionTemplateAssociationRepository.PinnedAssociationSnapshot.class,
            Mockito.RETURNS_DEEP_STUBS);
    var association = mock(StartSessionTemplateAssociationReadEvidence.Association.class);
    when(association.targetNamespace()).thenReturn("playable-dev");
    when(association.canonicalTenantId()).thenReturn(request.canonicalTenantId());
    when(association.templateId()).thenReturn(request.gameTemplateId());
    when(association.canonicalVersionId()).thenReturn(request.canonicalVersionId());
    when(association.publishWorkflowId()).thenReturn(request.publishWorkflowId());
    when(association.intakeRequestId()).thenReturn(request.worldIntakeRequestId());
    when(association.sourceOperationId()).thenReturn(request.sourceOperationId());
    when(association.worldSlug()).thenReturn(request.worldSlug());
    when(pinned.result().association()).thenReturn(association);
    when(repositories.templates().readHistoricalPinnedAssociation(any(), any(), Mockito.anyLong()))
        .thenReturn(Optional.of(pinned));
    var fixture =
        mock(
            CanonicalGameInstanceLaunchAssociationRepository.HumanLaunchAssociation.class,
            Mockito.RETURNS_DEEP_STUBS);
    when(fixture.association().isRunOwnedFixture()).thenReturn(true);
    when(repositories.associations().readWithCatalog(request.controlPlaneRequestId()))
        .thenReturn(Optional.of(fixture));

    assertThatThrownBy(() -> owner.continueRetained(request))
        .hasMessageContaining("not an ordinary one");
    verifyNoClientCalls();
  }

  @Test
  void aFinishedLaunchReturnsItsReceiptWithoutCallingAnyOwner() {
    var receipt = receipt(1L);
    var retained = launch(request, receipt.canonicalBytes());
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(retained));

    assertThat(owner.continueRetained(request)).isEqualTo(receipt);
    assertThat(
            owner.launch(claim("playable-dev", request.controlPlaneRequestId(), ATTEMPT), request))
        .isEqualTo(receipt);
    assertThat(owner.read(request.operatorOperationId())).contains(receipt);
    verifyNoClientCalls();
  }

  @Test
  void receiptBytesAreExactAndOnlyTheFirstPointerIsAccepted() {
    byte[] exact = receipt(1L).canonicalBytes();
    assertThat(OrdinaryFirstWalkLaunchResult.decode(exact)).isEqualTo(receipt(1L));
    assertThatThrownBy(() -> receipt(2L)).isInstanceOf(IllegalArgumentException.class);
    for (byte[] changed :
        new byte[][] {
          null,
          new byte[0],
          Arrays.copyOf(exact, exact.length - 1),
          Arrays.copyOf(exact, exact.length + 4),
          Arrays.copyOf(exact, OrdinaryFirstWalkLaunchResult.MAX_CANONICAL_BYTES + 1)
        }) {
      assertThatThrownBy(() -> OrdinaryFirstWalkLaunchResult.decode(changed))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private void retainOriginalAttempt(Launch retained) {
    var attempt = mock(GameSessionStartSessionOperatorAttemptRepository.AttemptSnapshot.class);
    when(attempt.ownerMutationId()).thenReturn(MUTATION);
    when(attempt.ownerAttemptId()).thenReturn(ATTEMPT);
    when(attempt.ownerFence()).thenReturn(7L);
    when(repositories.attempts().readHistoricalOwnerAttempt(retained.originalTuple(), ATTEMPT, 7L))
        .thenReturn(Optional.of(attempt));
  }

  private void verifyNoClientCalls() {
    verifyNoInteractions(
        clients.sources(),
        clients.tenants(),
        clients.policies(),
        clients.templates(),
        clients.registration(),
        clients.worldPreparation(),
        clients.worldActivation(),
        clients.worldHold(),
        clients.accountSettlement(),
        clients.startingItems());
  }

  private static Launch launch(OrdinaryFirstWalkLaunchRequest request, byte[] receipt) {
    return new Launch(
        request,
        mock(StartSessionPostAuthorizationExecutionTuple.class),
        ATTEMPT,
        7L,
        null,
        receipt);
  }

  private static AttemptClaim claim(String namespace, String controlRequest, UUID attempt) {
    return new AttemptClaim(namespace, controlRequest, attempt, MUTATION, new UUID(0, 24), 7L);
  }

  private OrdinaryFirstWalkLaunchResult receipt(long pointerVersion) {
    return new OrdinaryFirstWalkLaunchResult(
        request.operatorOperationId(),
        request.controlPlaneRequestId(),
        request.digest(),
        DIGEST,
        new UUID(0, 31),
        new UUID(0, 32),
        pointerVersion,
        DIGEST,
        new UUID(0, 33),
        DIGEST,
        new UUID(0, 34),
        DIGEST);
  }

  private static OrdinaryFirstWalkLaunchRequest request(String realmSlug) {
    return new OrdinaryFirstWalkLaunchRequest(
        new UUID(0, 1),
        new UUID(0, 2),
        new UUID(0, 3),
        new UUID(0, 4),
        91L,
        new UUID(0, 5),
        new UUID(0, 6),
        new UUID(0, 7),
        DIGEST,
        "first-world",
        realmSlug,
        "publish-workflow",
        DIGEST);
  }
}
