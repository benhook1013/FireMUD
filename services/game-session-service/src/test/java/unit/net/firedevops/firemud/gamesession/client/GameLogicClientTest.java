package net.firedevops.firemud.gamesession.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.security.GameplaySessionAttestationService;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomRequest;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.InventoryItem;
import net.firedevops.firemud.entitymanagement.v1.ListRoomGroundInventoryRequest;
import net.firedevops.firemud.entitymanagement.v1.ListRoomGroundInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.PickupItemFromRoomRequest;
import net.firedevops.firemud.entitymanagement.v1.PickupItemFromRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.QueryActorStateRequest;
import net.firedevops.firemud.entitymanagement.v1.QueryActorStateResponse;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryRequest;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.RoomGroundInventoryItem;
import net.firedevops.firemud.gamelogic.v1.CommunicationType;
import net.firedevops.firemud.gamelogic.v1.DropCarriedItemRequest;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.LookRequest;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.MoveResult;
import net.firedevops.firemud.gamelogic.v1.PickupVisibleRoomItemRequest;
import net.firedevops.firemud.gamelogic.v1.PlanCanonicalMoveRequest;
import net.firedevops.firemud.gamelogic.v1.PlanCanonicalMoveResponse;
import net.firedevops.firemud.gamelogic.v1.SendCommunicationRequest;
import net.firedevops.firemud.gamelogic.v1.SendCommunicationResponse;
import net.firedevops.firemud.gamesession.service.SessionContext;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class GameLogicClientTest {
  private static final String ACCOUNT_UUID = "b8d093f7-cb70-40ed-9fac-3c82d4bf28f1";
  private static final java.util.List<String> INVALID_ACCOUNT_IDS =
      java.util.Collections.unmodifiableList(
          java.util.Arrays.asList(
              null,
              "",
              "   ",
              "42",
              "acct:opaque/legacy",
              "00000000-0000-0000-0000-000000000000",
              ACCOUNT_UUID.toUpperCase(java.util.Locale.ROOT),
              " " + ACCOUNT_UUID + " ",
              "not-a-uuid"));
  private static final SessionContext SESSION_CONTEXT =
      new SessionContext(
          41L,
          22L,
          ACCOUNT_UUID,
          "",
          123L,
          "",
          1L,
          "R-1021",
          "",
          null,
          1L,
          "world",
          "realm",
          17L,
          "SHARED");

  @Test
  void resolveLookForwardsGameInstanceIdIntoRoomInstance() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.resolveLook(
            net.firedevops.firemud.gamelogic.v1.LookRequest.newBuilder()
                .setTenantId("22")
                .setSessionId("41")
                .setCharacterId("123")
                .setPreferredLocale("fr")
                .setRoomInstance(
                    RoomInstanceRef.newBuilder()
                        .setTenantId("22")
                        .setGameInstanceId("1")
                        .setRoomInstanceId("R-1021")
                        .build())
                .setSessionAttestation("attestation")
                .build()))
        .thenReturn(
            LookResult.newBuilder()
                .setRoomInstance(
                    RoomInstanceRef.newBuilder()
                        .setTenantId("22")
                        .setGameInstanceId("1")
                        .setRoomInstanceId("R-1021")
                        .build())
                .build());
    setStub(client, stub);

    LookResult result = client.resolveLook(SESSION_CONTEXT, "R-1021", "fr");

    assertThat(result.getRoomInstance().getGameInstanceId()).isEqualTo("1");
  }

  @Test
  void resolveLookIssuesAttestationBoundToDestinationRoomContext() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.resolveLook(any(LookRequest.class)))
        .thenReturn(
            LookResult.newBuilder()
                .setRoomInstance(
                    RoomInstanceRef.newBuilder()
                        .setTenantId("22")
                        .setGameInstanceId("1")
                        .setRoomInstanceId("R-2045")
                        .build())
                .build());
    setStub(client, stub);

    SessionContext destinationContext =
        new SessionContext(
            SESSION_CONTEXT.sessionId(),
            SESSION_CONTEXT.tenantId(),
            SESSION_CONTEXT.accountId(),
            SESSION_CONTEXT.loginName(),
            SESSION_CONTEXT.characterId(),
            SESSION_CONTEXT.characterName(),
            SESSION_CONTEXT.gameInstanceId(),
            "R-2045",
            SESSION_CONTEXT.jwt(),
            SESSION_CONTEXT.localeTag(),
            SESSION_CONTEXT.bootstrapGameInstanceId(),
            SESSION_CONTEXT.worldSlug(),
            SESSION_CONTEXT.realmSlug(),
            SESSION_CONTEXT.pointerVersion(),
            SESSION_CONTEXT.playableStateScope());

    client.resolveLook(destinationContext, "R-2045", "");

    ArgumentCaptor<LookRequest> requestCaptor = ArgumentCaptor.forClass(LookRequest.class);
    verify(stub).resolveLook(requestCaptor.capture());
    assertThat(requestCaptor.getValue().getRoomInstance().getRoomInstanceId()).isEqualTo("R-2045");
    assertThat(requestCaptor.getValue().getSessionAttestation())
        .isEqualTo("destination-attestation");
  }

  @Test
  void queryActorStateForwardsScopedAttestationThroughGameLogic() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    QueryActorStateRequest request =
        QueryActorStateRequest.newBuilder()
            .setTenantId("22")
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .build();
    when(stub.queryActorState(request))
        .thenReturn(QueryActorStateResponse.newBuilder().setCharacterId("123").build());
    setStub(client, stub);

    QueryActorStateResponse result = client.queryActorState(SESSION_CONTEXT);

    assertThat(result.getCharacterId()).isEqualTo("123");
  }

  @Test
  void resolveMoveForwardsGameInstanceIdIntoRoomInstance() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.resolveMove(
            net.firedevops.firemud.gamelogic.v1.MoveRequest.newBuilder()
                .setTenantId("22")
                .setSessionId("41")
                .setCharacterId("123")
                .setPreferredLocale("")
                .setRoomInstance(
                    RoomInstanceRef.newBuilder()
                        .setTenantId("22")
                        .setGameInstanceId("1")
                        .setRoomInstanceId("R-1021")
                        .build())
                .setDirection("north")
                .setSessionAttestation("attestation")
                .build()))
        .thenReturn(MoveResult.newBuilder().setSuccess(true).build());
    setStub(client, stub);

    MoveResult result = client.resolveMove(SESSION_CONTEXT, "R-1021", "north", "");

    assertThat(result.getSuccess()).isTrue();
  }

  @Test
  void canonicalMoveUsesThePeerQualifiedPlannerAndRejectsAChangedDestination() throws Exception {
    var client = newClient();
    var stub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var deadlineStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var credentialStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var interceptorStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var outboundStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var configuredStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(deadlineStub);
    when(deadlineStub.withCallCredentials(any(GrpcServerPeerIdentityCallCredentials.class)))
        .thenReturn(credentialStub);
    when(credentialStub.withInterceptors(any(GrpcServerPeerIdentityClientInterceptor.class)))
        .thenReturn(interceptorStub);
    when(interceptorStub.withMaxOutboundMessageSize(2048)).thenReturn(outboundStub);
    when(outboundStub.withMaxInboundMessageSize(128)).thenReturn(configuredStub);
    var request =
        PlanCanonicalMoveRequest.newBuilder()
            .setSchemaVersion(1)
            .setCanonicalTenantUuid("00000000-0000-0000-0000-000000000021")
            .setCanonicalGameInstanceUuid("00000000-0000-0000-0000-000000000022")
            .setPlayableStateNamespaceUuid("00000000-0000-0000-0000-000000000023")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setCharacterUuid("00000000-0000-0000-0000-000000000025")
            .setOperationalRegionUuid("00000000-0000-0000-0000-000000000026")
            .setDirection("EAST")
            .setRoute(
                CanonicalWorldMovementRoute.newBuilder()
                    .setSchemaVersion(1)
                    .setPlacementOperationUuid("00000000-0000-0000-0000-000000000024")
                    .setCharacterUuid("00000000-0000-0000-0000-000000000025")
                    .setDirection("EAST")
                    .setFromRoomInstanceId(17)
                    .setFromLocationVersion(3)
                    .setToRoomInstanceId(18)
                    .setOperationalRegionUuid("00000000-0000-0000-0000-000000000026")
                    .setLifecycleEpoch(1))
            .build();
    var plan = PlanCanonicalMoveResponse.newBuilder().setSchemaVersion(1).setToRoomInstanceId(18);
    when(configuredStub.planCanonicalMove(request))
        .thenReturn(plan.build(), plan.setToRoomInstanceId(19).build());
    setStub(client, stub);

    assertThat(client.planCanonicalMove("test", request)).isEqualTo(18);
    assertThatThrownBy(() -> client.planCanonicalMove("test", request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Game Logic changed the exact World movement destination");
    verify(stub, times(2)).withDeadlineAfter(5L, TimeUnit.SECONDS);
    verify(deadlineStub, times(2))
        .withCallCredentials(any(GrpcServerPeerIdentityCallCredentials.class));
    verify(credentialStub, times(2))
        .withInterceptors(any(GrpcServerPeerIdentityClientInterceptor.class));
    verify(interceptorStub, times(2)).withMaxOutboundMessageSize(2048);
    verify(outboundStub, times(2)).withMaxInboundMessageSize(128);
    verify(configuredStub, times(2)).planCanonicalMove(request);
  }

  @Test
  void readinessPingUsesShortDeadlineWithoutPlayerRequestOrAttestation() throws Exception {
    var attestationService = mock(GameplaySessionAttestationService.class);
    var client =
        new GameLogicClient(
            new ServiceEndpointsProperties(),
            new CommonGrpcClientProperties(),
            mock(GrpcChannelFactory.class),
            BlockingGrpcStubCustomizer.noop(),
            attestationService);
    var stub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    var boundedStub = mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(2L, TimeUnit.SECONDS)).thenReturn(boundedStub);
    var expected =
        net.firedevops.firemud.gamelogic.v1.PingResponse.newBuilder().setMessage("pong").build();
    when(boundedStub.ping(net.firedevops.firemud.gamelogic.v1.PingRequest.getDefaultInstance()))
        .thenReturn(expected);
    setStub(client, stub);

    assertThat(client.pingForReadiness()).isEqualTo(expected);
    verify(stub).withDeadlineAfter(2L, TimeUnit.SECONDS);
    verify(boundedStub).ping(net.firedevops.firemud.gamelogic.v1.PingRequest.getDefaultInstance());
    org.mockito.Mockito.verifyNoMoreInteractions(stub, boundedStub);
    org.mockito.Mockito.verifyNoInteractions(attestationService);
  }

  @Test
  void gameLogicStubRetainsConfiguredWorkloadCredentials() {
    var credentials = mock(io.grpc.CallCredentials.class);
    var customizer =
        new BlockingGrpcStubCustomizer() {
          @Override
          public <T extends io.grpc.stub.AbstractStub<T>> T customize(T stub) {
            return stub.withCallCredentials(credentials);
          }
        };
    var client =
        new GameLogicClient(
            new ServiceEndpointsProperties(),
            new CommonGrpcClientProperties(),
            mock(GrpcChannelFactory.class),
            customizer,
            mock(GameplaySessionAttestationService.class));

    var stub = client.buildStub(mock(io.grpc.ManagedChannel.class));

    assertThat(stub.getCallOptions().getCredentials()).isSameAs(credentials);
    assertThat(stub.withDeadlineAfter(2L, TimeUnit.SECONDS).getCallOptions().getCredentials())
        .isSameAs(credentials);
  }

  @Test
  void resolveLookRejectsLegacyRuntimeRoomIdsBeforeDispatch() {
    GameLogicClient client = newClient();

    assertThatThrownBy(() -> client.resolveLook(SESSION_CONTEXT, "room-1021", "fr"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("roomInstanceId must be a runtime room id like R-1021");
  }

  @Test
  void queryInventoryUsesGameLogicItemRuntimeRpc() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    QueryInventoryRequest request =
        QueryInventoryRequest.newBuilder()
            .setTenantId("22")
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .build();
    when(stub.queryInventory(request))
        .thenReturn(
            QueryInventoryResponse.newBuilder()
                .addItems(InventoryItem.newBuilder().setItemId("7").setItemName("Torch").build())
                .build());
    setStub(client, stub);

    QueryInventoryResponse response = client.queryInventory(SESSION_CONTEXT);

    assertThat(response.getItemsList())
        .extracting(InventoryItem::getItemName)
        .containsExactly("Torch");
  }

  @Test
  void queryInventoryRejectsLegacyRuntimeRoomIdsInSessionContextBeforeDispatch() {
    GameLogicClient client = newClient();
    SessionContext legacyRoomContext =
        new SessionContext(
            SESSION_CONTEXT.sessionId(),
            SESSION_CONTEXT.tenantId(),
            SESSION_CONTEXT.accountId(),
            SESSION_CONTEXT.loginName(),
            SESSION_CONTEXT.characterId(),
            SESSION_CONTEXT.characterName(),
            SESSION_CONTEXT.gameInstanceId(),
            "room-1021",
            SESSION_CONTEXT.jwt(),
            SESSION_CONTEXT.localeTag(),
            SESSION_CONTEXT.bootstrapGameInstanceId(),
            SESSION_CONTEXT.worldSlug(),
            SESSION_CONTEXT.realmSlug(),
            SESSION_CONTEXT.pointerVersion(),
            SESSION_CONTEXT.playableStateScope());

    assertThatThrownBy(() -> client.queryInventory(legacyRoomContext))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("roomInstanceId must be a runtime room id like R-1021");
  }

  @Test
  void pickupItemForwardsRoomAndEffectContextThroughGameLogic() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    PickupItemFromRoomRequest request =
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("22")
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1021")
            .setItemId("7")
            .setItemInstanceId("item-7")
            .setContainerInstanceId("ground-1021")
            .setStackFamilyKey("iron")
            .setQuantity(2)
            .setSessionAttestation("attestation")
            .setEffectId("effect-1")
            .build();
    when(stub.pickupItemFromRoom(request))
        .thenReturn(
            PickupItemFromRoomResponse.newBuilder()
                .setInventoryItem(
                    InventoryItem.newBuilder()
                        .setItemId("7")
                        .setItemName("Arrow")
                        .setQuantity(2)
                        .build())
                .build());
    setStub(client, stub);

    PickupItemFromRoomResponse response =
        client.pickupItemFromRoom(
            SESSION_CONTEXT, "R-1021", "7", "item-7", "ground-1021", "iron", 2, "effect-1");

    assertThat(response.getInventoryItem().getItemName()).isEqualTo("Arrow");
  }

  @Test
  void pickupVisibleRoomItemForwardsRawReferenceAndSessionContextThroughGameLogic()
      throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    PickupVisibleRoomItemRequest request =
        PickupVisibleRoomItemRequest.newBuilder()
            .setTenantId("22")
            .setSessionId("41")
            .setAccountId(ACCOUNT_UUID)
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setRoomInstanceId("R-1021")
            .setItemReference("torch1")
            .setQuantity(1)
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .setEffectId("effect-1")
            .build();
    when(stub.pickupVisibleRoomItem(request))
        .thenReturn(
            PickupItemFromRoomResponse.newBuilder()
                .setInventoryItem(InventoryItem.newBuilder().setItemName("Torch"))
                .build());
    setStub(client, stub);

    PickupItemFromRoomResponse response =
        client.pickupVisibleRoomItem(SESSION_CONTEXT, "torch1", 1, "effect-1");

    assertThat(response.getInventoryItem().getItemName()).isEqualTo("Torch");
  }

  @Test
  void sendCommunicationForwardsCanonicalAccountUuidUnchanged() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.sendCommunication(any(SendCommunicationRequest.class)))
        .thenReturn(SendCommunicationResponse.getDefaultInstance());
    setStub(client, stub);

    client.sendCommunication(
        sessionContextWithAccountId(ACCOUNT_UUID),
        "Sora",
        "R-1021",
        CommunicationType.SAY,
        "hello",
        null,
        null,
        null);
    ArgumentCaptor<SendCommunicationRequest> requestCaptor =
        ArgumentCaptor.forClass(SendCommunicationRequest.class);
    verify(stub).sendCommunication(requestCaptor.capture());
    assertThat(requestCaptor.getValue().getAccountId()).isEqualTo(ACCOUNT_UUID);
  }

  @Test
  void sendCommunicationRejectsInvalidAccountUuidBeforeRpc() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    setStub(client, stub);

    for (String accountId : INVALID_ACCOUNT_IDS) {
      assertThatThrownBy(() ->
              client.sendCommunication(
                  sessionContextWithAccountId(accountId),
                  "Sora",
                  "R-1021",
                  CommunicationType.SAY,
                  "hello",
                  null,
                  null,
                  null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("canonical non-nil Account UUID");
    }

    verify(stub, never()).sendCommunication(any(SendCommunicationRequest.class));
  }

  @Test
  void listRoomGroundInventoryForwardsCurrentGameRoomAndAttestation() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    ListRoomGroundInventoryRequest request =
        ListRoomGroundInventoryRequest.newBuilder()
            .setTenantId("22")
            .setGameInstanceId("1")
            .setRoomInstanceId("R-1021")
            .setSessionAttestation("attestation")
            .build();
    when(stub.listRoomGroundInventory(request))
        .thenReturn(
            ListRoomGroundInventoryResponse.newBuilder()
                .addItems(
                    RoomGroundInventoryItem.newBuilder()
                        .setItemId("7")
                        .setItemName("Torch")
                        .build())
                .build());
    setStub(client, stub);

    ListRoomGroundInventoryResponse response =
        client.listRoomGroundInventory(SESSION_CONTEXT, "R-1021");

    assertThat(response.getItemsList())
        .extracting(RoomGroundInventoryItem::getItemName)
        .containsExactly("Torch");
  }

  @Test
  void dropItemForwardsRoomContainerStackAndEffectContextThroughGameLogic() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    DropItemToRoomRequest request =
        DropItemToRoomRequest.newBuilder()
            .setTenantId("22")
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1021")
            .setItemId("7")
            .setItemInstanceId("item-7")
            .setContainerInstanceId("container-7")
            .setStackFamilyKey("iron")
            .setQuantity(2)
            .setSessionAttestation("attestation")
            .setEffectId("effect-1")
            .build();
    when(stub.dropItemToRoom(request))
        .thenReturn(
            DropItemToRoomResponse.newBuilder()
                .setRoomGroundItem(
                    RoomGroundInventoryItem.newBuilder()
                        .setItemId("7")
                        .setItemName("Arrow")
                        .setQuantity(2)
                        .build())
                .build());
    setStub(client, stub);

    DropItemToRoomResponse response =
        client.dropItemToRoom(
            SESSION_CONTEXT, "R-1021", "7", "item-7", "container-7", "iron", 2, "effect-1");

    assertThat(response.getRoomGroundItem().getItemName()).isEqualTo("Arrow");
  }

  @Test
  void dropCarriedItemForwardsRawReferenceAndSessionContextThroughGameLogic() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    DropCarriedItemRequest request =
        DropCarriedItemRequest.newBuilder()
            .setTenantId("22")
            .setSessionId("41")
            .setAccountId(ACCOUNT_UUID)
            .setCharacterId("123")
            .setGameInstanceId("1")
            .setRoomInstanceId("R-1021")
            .setItemReference("torch1")
            .setQuantity(1)
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .setEffectId("effect-1")
            .build();
    when(stub.dropCarriedItem(request))
        .thenReturn(
            DropItemToRoomResponse.newBuilder()
                .setRoomGroundItem(RoomGroundInventoryItem.newBuilder().setItemName("Torch"))
                .build());
    setStub(client, stub);

    DropItemToRoomResponse response =
        client.dropCarriedItem(SESSION_CONTEXT, "torch1", 1, "effect-1");

    assertThat(response.getRoomGroundItem().getItemName()).isEqualTo("Torch");
  }

  @Test
  void pickupVisibleRoomItemRejectsInvalidAccountUuidBeforeDispatch() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    setStub(client, stub);

    for (String accountId : INVALID_ACCOUNT_IDS) {
      var response =
          client.pickupVisibleRoomItem(sessionContextWithAccountId(accountId), "torch1", 1);
      assertThat(response.getError().getCode()).isEqualTo("INVENTORY_UNAVAILABLE");
    }
    verify(stub, never()).pickupVisibleRoomItem(any(PickupVisibleRoomItemRequest.class));
  }

  @Test
  void dropCarriedItemRejectsInvalidAccountUuidBeforeDispatch() throws Exception {
    GameLogicClient client = newClient();
    GameLogicServiceGrpc.GameLogicServiceBlockingStub stub =
        mock(GameLogicServiceGrpc.GameLogicServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    setStub(client, stub);

    for (String accountId : INVALID_ACCOUNT_IDS) {
      var response = client.dropCarriedItem(sessionContextWithAccountId(accountId), "torch1", 1);
      assertThat(response.getError().getCode()).isEqualTo("INVENTORY_UNAVAILABLE");
    }
    verify(stub, never()).dropCarriedItem(any(DropCarriedItemRequest.class));
  }

  @Test
  void queryInventoryFailsClosedWhenSessionContextDropsAdmittedPlayableStateScope() {
    GameLogicClient client = newClient();
    SessionContext missingScope =
        new SessionContext(
            SESSION_CONTEXT.sessionId(),
            SESSION_CONTEXT.tenantId(),
            SESSION_CONTEXT.accountId(),
            SESSION_CONTEXT.loginName(),
            SESSION_CONTEXT.characterId(),
            SESSION_CONTEXT.characterName(),
            SESSION_CONTEXT.gameInstanceId(),
            SESSION_CONTEXT.roomInstanceId(),
            SESSION_CONTEXT.jwt(),
            SESSION_CONTEXT.localeTag(),
            SESSION_CONTEXT.bootstrapGameInstanceId(),
            SESSION_CONTEXT.worldSlug(),
            SESSION_CONTEXT.realmSlug(),
            SESSION_CONTEXT.pointerVersion(),
            null);

    assertThatThrownBy(() -> client.queryInventory(missingScope))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Missing admitted playableStateScope");
  }

  @Test
  void queryInventoryFailsClosedWhenSessionContextDropsPartOfAdmittedRoutingBundle() {
    GameLogicClient client = newClient();
    SessionContext partialRouting =
        new SessionContext(
            SESSION_CONTEXT.sessionId(),
            SESSION_CONTEXT.tenantId(),
            SESSION_CONTEXT.accountId(),
            SESSION_CONTEXT.loginName(),
            SESSION_CONTEXT.characterId(),
            SESSION_CONTEXT.characterName(),
            SESSION_CONTEXT.gameInstanceId(),
            SESSION_CONTEXT.roomInstanceId(),
            SESSION_CONTEXT.jwt(),
            SESSION_CONTEXT.localeTag(),
            SESSION_CONTEXT.bootstrapGameInstanceId(),
            SESSION_CONTEXT.worldSlug(),
            SESSION_CONTEXT.realmSlug(),
            0L,
            SESSION_CONTEXT.playableStateScope());

    assertThatThrownBy(() -> client.queryInventory(partialRouting))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Incomplete admitted routing bundle");
  }

  @Test
  void queryInventoryFailsClosedWhenSessionContextDropsEntireAdmittedRoutingBundle() {
    GameLogicClient client = newClient();
    SessionContext missingRouting =
        new SessionContext(
            SESSION_CONTEXT.sessionId(),
            SESSION_CONTEXT.tenantId(),
            SESSION_CONTEXT.accountId(),
            SESSION_CONTEXT.loginName(),
            SESSION_CONTEXT.characterId(),
            SESSION_CONTEXT.characterName(),
            SESSION_CONTEXT.gameInstanceId(),
            SESSION_CONTEXT.roomInstanceId(),
            SESSION_CONTEXT.jwt(),
            SESSION_CONTEXT.localeTag(),
            SESSION_CONTEXT.bootstrapGameInstanceId(),
            null,
            null,
            0L,
            SESSION_CONTEXT.playableStateScope());

    assertThatThrownBy(() -> client.queryInventory(missingRouting))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Missing admitted routing bundle");
  }

  private static GameLogicClient newClient() {
    GameplaySessionAttestationService attestationService =
        mock(GameplaySessionAttestationService.class);
    when(attestationService.issueGameplaySessionAttestation(
            "22", "41", ACCOUNT_UUID, "123", "1", "R-1021", "world", "realm", "17", "SHARED"))
        .thenReturn("attestation");
    when(attestationService.issueGameplaySessionAttestation(
            "22", "41", ACCOUNT_UUID, "123", "1", "R-2045", "world", "realm", "17", "SHARED"))
        .thenReturn("destination-attestation");
    return new GameLogicClient(
        new ServiceEndpointsProperties(),
        new CommonGrpcClientProperties(),
        mock(GrpcChannelFactory.class),
        BlockingGrpcStubCustomizer.noop(),
        attestationService);
  }

  private static SessionContext sessionContextWithAccountId(String accountId) {
    return new SessionContext(
        SESSION_CONTEXT.sessionId(),
        SESSION_CONTEXT.tenantId(),
        accountId,
        SESSION_CONTEXT.loginName(),
        SESSION_CONTEXT.characterId(),
        SESSION_CONTEXT.characterName(),
        SESSION_CONTEXT.gameInstanceId(),
        SESSION_CONTEXT.roomInstanceId(),
        SESSION_CONTEXT.jwt(),
        SESSION_CONTEXT.localeTag(),
        SESSION_CONTEXT.bootstrapGameInstanceId(),
        SESSION_CONTEXT.worldSlug(),
        SESSION_CONTEXT.realmSlug(),
        SESSION_CONTEXT.pointerVersion(),
        SESSION_CONTEXT.playableStateScope());
  }

  private static void setStub(GameLogicClient client, Object stub) throws Exception {
    Field field =
        net.firedevops.firemud.common.grpc.AbstractBlockingGrpcClient.class.getDeclaredField(
            "stub");
    field.setAccessible(true);
    field.set(client, stub);
  }
}
