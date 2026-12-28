package net.firedevops.firemud.entitymanagement.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.security.GameplaySessionAttestationClaims;
import net.firedevops.firemud.common.security.GameplaySessionAttestationException;
import net.firedevops.firemud.common.security.GameplaySessionAttestationService;
import net.firedevops.firemud.common.security.PublicationReadGuard;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.dto.ActorConditionStateDto;
import net.firedevops.firemud.entitymanagement.dto.ActorResourceStateDto;
import net.firedevops.firemud.entitymanagement.dto.ActorStateDto;
import net.firedevops.firemud.entitymanagement.dto.RoomEntityDto;
import net.firedevops.firemud.entitymanagement.dto.RuntimeInstanceCleanupResultDto;
import net.firedevops.firemud.entitymanagement.effect.EffectPayloadParser;
import net.firedevops.firemud.entitymanagement.repository.EntityMutationEffectRepository;
import net.firedevops.firemud.entitymanagement.service.ActorConditionMutationService;
import net.firedevops.firemud.entitymanagement.service.ActorStateService;
import net.firedevops.firemud.entitymanagement.service.CharacterService;
import net.firedevops.firemud.entitymanagement.service.ContainerService;
import net.firedevops.firemud.entitymanagement.service.EntityDraftDesignDigestService;
import net.firedevops.firemud.entitymanagement.service.EntityTemplateReferenceService;
import net.firedevops.firemud.entitymanagement.service.EntityUpgradeValidationService;
import net.firedevops.firemud.entitymanagement.service.EquipmentService;
import net.firedevops.firemud.entitymanagement.service.InventoryService;
import net.firedevops.firemud.entitymanagement.service.PingService;
import net.firedevops.firemud.entitymanagement.service.RoomEntityService;
import net.firedevops.firemud.entitymanagement.service.RuntimeInstanceCleanupService;
import net.firedevops.firemud.entitymanagement.v1.ApplyActorConditionRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyActorConditionResponse;
import net.firedevops.firemud.entitymanagement.v1.ContainerItem;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomRequest;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.EntityType;
import net.firedevops.firemud.entitymanagement.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.entitymanagement.v1.GetDraftDesignDigestResponse;
import net.firedevops.firemud.entitymanagement.v1.ListCharactersByAccountRequest;
import net.firedevops.firemud.entitymanagement.v1.ListCharactersByAccountResponse;
import net.firedevops.firemud.entitymanagement.v1.ListContainerContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ListContainerContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ListEquipmentRequest;
import net.firedevops.firemud.entitymanagement.v1.ListEquipmentResponse;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ListRoomGroundInventoryRequest;
import net.firedevops.firemud.entitymanagement.v1.ListRoomGroundInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.PickupItemFromRoomRequest;
import net.firedevops.firemud.entitymanagement.v1.PickupItemFromRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.PingRequest;
import net.firedevops.firemud.entitymanagement.v1.PingResponse;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PutItemIntoContainerRequest;
import net.firedevops.firemud.entitymanagement.v1.PutItemIntoContainerResponse;
import net.firedevops.firemud.entitymanagement.v1.QueryActorStateRequest;
import net.firedevops.firemud.entitymanagement.v1.QueryActorStateResponse;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryRequest;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.ReloadHint;
import net.firedevops.firemud.entitymanagement.v1.RemoveEquipmentRequest;
import net.firedevops.firemud.entitymanagement.v1.RemoveEquipmentResponse;
import net.firedevops.firemud.entitymanagement.v1.TakeItemFromContainerRequest;
import net.firedevops.firemud.entitymanagement.v1.TakeItemFromContainerResponse;
import net.firedevops.firemud.entitymanagement.v1.ValidateEntityUpgradeMappingsRequest;
import net.firedevops.firemud.entitymanagement.v1.ValidateEntityUpgradeMappingsResponse;
import net.firedevops.firemud.entitymanagement.v1.WearEquipmentItemRequest;
import net.firedevops.firemud.entitymanagement.v1.WearEquipmentItemResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class EntityManagementGrpcServiceTest {
  private static final java.util.UUID ORDINARY_OWNER =
      java.util.UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final String TEST_NAMESPACE = "test";

  private EntityManagementGrpcService configuredService(
      String workloadNamespace, EntityDraftDesignDigestService digestService) {
    return new EntityManagementGrpcService(
        Mockito.mock(PingService.class),
        Mockito.mock(CharacterService.class),
        Mockito.mock(ActorStateService.class),
        Mockito.mock(ActorConditionMutationService.class),
        digestService,
        Mockito.mock(EquipmentService.class),
        Mockito.mock(InventoryService.class),
        Mockito.mock(ContainerService.class),
        Mockito.mock(RoomEntityService.class),
        Mockito.mock(RuntimeInstanceCleanupService.class),
        effectReplayService(),
        Mockito.mock(EntityUpgradeValidationService.class),
        Mockito.mock(EntityTemplateReferenceService.class),
        attestationService(),
        new SimpleMeterRegistry(),
        Mockito.mock(EffectPayloadParser.class),
        workloadNamespace);
  }

  @Test
  void missingOrInvalidConfiguredWorkloadNamespaceDeniesDigestReadBeforeOwnerRead() {
    try {
      for (String workloadNamespace : new String[] {null, "", " ", "not a namespace"}) {
        EntityDraftDesignDigestService digestService =
            Mockito.mock(EntityDraftDesignDigestService.class);
        EntityManagementGrpcService service = configuredService(workloadNamespace, digestService);
        SessionContext.setContext(
            null, List.of(), Map.of(), true, "game-design-service", "test-instance");

        GetDraftDesignDigestResponse response =
            invokeDigestWithPeer(service, fullDigestRequest("1", "7"), peer("game-design-service"));

        assertEquals("PERMISSION_DENIED", response.getError().getCode());
        verifyNoInteractions(digestService);
      }

      EntityDraftDesignDigestService digestService =
          Mockito.mock(EntityDraftDesignDigestService.class);
      EntityManagementGrpcService service =
          new EntityManagementGrpcService(
              Mockito.mock(PingService.class),
              Mockito.mock(CharacterService.class),
              digestService,
              Mockito.mock(EquipmentService.class),
              Mockito.mock(InventoryService.class),
              Mockito.mock(ContainerService.class),
              Mockito.mock(RoomEntityService.class),
              effectReplayService(),
              Mockito.mock(EntityUpgradeValidationService.class),
              attestationService(),
              new SimpleMeterRegistry());
      SessionContext.setContext(
          null, List.of(), Map.of(), true, "game-design-service", "test-instance");
      GetDraftDesignDigestResponse response =
          invokeDigestWithPeer(service, fullDigestRequest("1", "7"), peer("game-design-service"));

      assertEquals("PERMISSION_DENIED", response.getError().getCode());
      verifyNoInteractions(digestService);
    } finally {
      SessionContext.clear();
    }
  }

  private static PublicationReadGuard publicationReadGuard() {
    return new PublicationReadGuard(TEST_NAMESPACE);
  }

  private static void runAsGameDesign(Runnable action) {
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity(
                "spiffe://firemud/ns/test/sa/game-design-service",
                TEST_NAMESPACE,
                "game-design-service"))
        .run(action);
  }

  private static GrpcPeerIdentity peer(String service) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + TEST_NAMESPACE + "/sa/" + service, TEST_NAMESPACE, service);
  }

  private static void runWithPeer(GrpcPeerIdentity peer, Runnable action) {
    Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).run(action);
  }

  private EntityManagementGrpcService characterRosterService(
      CharacterService characterService, String workloadNamespace) {
    return new EntityManagementGrpcService(
        Mockito.mock(PingService.class),
        characterService,
        Mockito.mock(ActorStateService.class),
        Mockito.mock(ActorConditionMutationService.class),
        Mockito.mock(EntityDraftDesignDigestService.class),
        Mockito.mock(EquipmentService.class),
        Mockito.mock(InventoryService.class),
        Mockito.mock(ContainerService.class),
        Mockito.mock(RoomEntityService.class),
        Mockito.mock(RuntimeInstanceCleanupService.class),
        effectReplayService(),
        Mockito.mock(EntityUpgradeValidationService.class),
        Mockito.mock(EntityTemplateReferenceService.class),
        attestationService(),
        new SimpleMeterRegistry(),
        Mockito.mock(EffectPayloadParser.class),
        workloadNamespace);
  }

  private static ListCharactersByAccountRequest characterRosterRequest(
      String tenantId, String accountId, String gameInstanceId) {
    return ListCharactersByAccountRequest.newBuilder()
        .setTenantId(tenantId)
        .setAccountId(accountId)
        .setGameInstanceId(gameInstanceId)
        .setPlayableStateScope(
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_SHARED)
        .build();
  }

  private static ListCharactersByAccountResponse invokeCharacterRoster(
      EntityManagementGrpcService service, ListCharactersByAccountRequest request) {
    AtomicReference<ListCharactersByAccountResponse> ref = new AtomicReference<>();
    service.listCharactersByAccount(
        request,
        new StreamObserver<>() {
          @Override
          public void onNext(ListCharactersByAccountResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });
    return ref.get();
  }

  private static ListCharactersByAccountResponse invokeCharacterRosterWithPeer(
      EntityManagementGrpcService service,
      ListCharactersByAccountRequest request,
      GrpcPeerIdentity peer) {
    AtomicReference<ListCharactersByAccountResponse> ref = new AtomicReference<>();
    runWithPeer(peer, () -> ref.set(invokeCharacterRoster(service, request)));
    return ref.get();
  }

  private static GrpcPeerIdentity peer(String namespace, String service) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static GetDraftDesignDigestResponse invokeDigest(
      EntityManagementGrpcService service, GetDraftDesignDigestRequest request) {
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    service.getDraftDesignDigest(
        request,
        new StreamObserver<>() {
          @Override
          public void onNext(GetDraftDesignDigestResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });
    return ref.get();
  }

  private static GetDraftDesignDigestResponse invokeDigestWithPeer(
      EntityManagementGrpcService service,
      GetDraftDesignDigestRequest request,
      GrpcPeerIdentity peer) {
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runWithPeer(peer, () -> ref.set(invokeDigest(service, request)));
    return ref.get();
  }

  private static GetDraftDesignDigestRequest fullDigestRequest(String tenantId, String versionId) {
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.full(tenantId, versionId, "request-7");
    return GetDraftDesignDigestRequest.newBuilder()
        .setTenantId(binding.tenantId())
        .setVersionId(binding.versionId())
        .setPublishRequestId(binding.publishRequestId())
        .setDerivedWorkflowIdentity(binding.derivedWorkflowIdentity())
        .setRequestDigest(binding.requestDigest())
        .build();
  }

  private GameplaySessionAttestationService attestationService() {
    GameplaySessionAttestationService service =
        Mockito.mock(GameplaySessionAttestationService.class);
    Mockito.when(service.requireValid(Mockito.anyString())).thenReturn(attestationClaims("7"));
    return service;
  }

  private GameplaySessionAttestationClaims attestationClaims(String characterId) {
    return attestationClaims(characterId, "R-1");
  }

  private GameplaySessionAttestationClaims attestationClaims(String characterId, String room) {
    return new GameplaySessionAttestationClaims(
        "GAMEPLAY_SESSION",
        "1",
        "41",
        "test-account",
        characterId,
        "GI-1",
        room,
        "demo",
        "production",
        "17",
        "SHARED");
  }

  private EntityMutationEffectReplayService effectReplayService() {
    EntityMutationEffectReplayService service =
        Mockito.mock(EntityMutationEffectReplayService.class);
    Mockito.when(
            service.execute(
                Mockito.anyLong(),
                Mockito.nullable(String.class),
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenAnswer(invocation -> {
          String effectId = invocation.getArgument(1);
          if (effectId == null || effectId.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "Effect id is required for replay-guarded mutations");
          }
          return ((java.util.function.Supplier<?>) invocation.getArgument(4)).get();
        });
    return service;
  }

  private EntityManagementGrpcService newService(
      PingService pingService,
      CharacterService characterService,
      EquipmentService equipmentService,
      InventoryService inventoryService,
      RoomEntityService roomEntityService,
      io.micrometer.core.instrument.MeterRegistry meterRegistry) {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    ContainerService containerService = Mockito.mock(ContainerService.class);
    return new EntityManagementGrpcService(
        pingService,
        characterService,
        digestService,
        equipmentService,
        inventoryService,
        containerService,
        roomEntityService,
        effectReplayService(),
        Mockito.mock(EntityUpgradeValidationService.class),
        attestationService(),
        meterRegistry);
  }

  private EntityManagementGrpcService newServiceWithoutContext(
      PingService pingService,
      CharacterService characterService,
      EquipmentService equipmentService,
      InventoryService inventoryService,
      ContainerService containerService,
      RoomEntityService roomEntityService,
      io.micrometer.core.instrument.MeterRegistry meterRegistry) {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    SessionContext.clear();
    return new EntityManagementGrpcService(
        pingService,
        characterService,
        digestService,
        equipmentService,
        inventoryService,
        containerService,
        roomEntityService,
        effectReplayService(),
        Mockito.mock(EntityUpgradeValidationService.class),
        attestationService(),
        meterRegistry);
  }

  private EntityManagementGrpcService newService(
      PingService pingService,
      CharacterService characterService,
      EquipmentService equipmentService,
      InventoryService inventoryService,
      ContainerService containerService,
      RoomEntityService roomEntityService,
      io.micrometer.core.instrument.MeterRegistry meterRegistry) {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    return new EntityManagementGrpcService(
        pingService,
        characterService,
        digestService,
        equipmentService,
        inventoryService,
        containerService,
        roomEntityService,
        effectReplayService(),
        Mockito.mock(EntityUpgradeValidationService.class),
        attestationService(),
        meterRegistry);
  }

  @Test
  void getDraftDesignDigestReturnsVersionScopedDigest() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    var meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    Mockito.when(digestService.getDraftDesignDigest("1", "7"))
        .thenReturn(
            new EntityDraftDesignDigestService.EntityDraftDesignDigest(
                "1", "7", "version:7", "digest-entity", 1));
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry,
            publicationReadGuard());

    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runAsGameDesign(() ->
        service.getDraftDesignDigest(
            fullDigestRequest("1", "7"),
            new StreamObserver<>() {
              @Override
              public void onNext(GetDraftDesignDigestResponse value) {
                ref.set(value);
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            }));

    assertEquals("7", ref.get().getVersionId());
    assertEquals("version:7", ref.get().getAppliedCommitId());
  }

  @Test
  void getDraftDesignDigestRejectsJwtOnlyCaller() {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(CharacterService.class),
            digestService,
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(ContainerService.class),
            Mockito.mock(RoomEntityService.class),
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    service.getDraftDesignDigest(
        fullDigestRequest("1", "7"),
        new StreamObserver<>() {
          @Override
          public void onNext(GetDraftDesignDigestResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });
    assertEquals("PERMISSION_DENIED", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsWrongPeerBeforeReadingDigest() {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(CharacterService.class),
            digestService,
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(ContainerService.class),
            Mockito.mock(RoomEntityService.class),
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "forged-but-not-authoritative", "instance-1");

    GetDraftDesignDigestResponse response =
        invokeDigestWithPeer(
            service, fullDigestRequest("1", "7"), peer("world-management-service"));

    assertEquals("PERMISSION_DENIED", response.getError().getCode());
    verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsUserOrAdminJwtBeforeReadingDigest() {
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(CharacterService.class),
            digestService,
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(ContainerService.class),
            Mockito.mock(RoomEntityService.class),
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry(),
            publicationReadGuard());

    runWithPeer(
        peer("game-design-service"),
        () -> {
          SessionContext.setContext("42", List.of(), Map.of(), false, "game-design-service", null);
          assertEquals(
              "PERMISSION_DENIED",
              invokeDigest(service, fullDigestRequest("1", "7")).getError().getCode());
          SessionContext.setContext(
              "42", List.of("platformAdmin"), Map.of(), false, "game-design-service", null);
          assertEquals(
              "PERMISSION_DENIED",
              invokeDigest(service, fullDigestRequest("1", "7")).getError().getCode());
        });
    verifyNoInteractions(digestService);
  }

  @Test
  void pingReturnsPong() {
    PingService pingService = Mockito.mock(PingService.class);
    Mockito.when(pingService.ping()).thenReturn("pong");
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PingResponse> ref = new AtomicReference<>();
    service.ping(
        PingRequest.getDefaultInstance(),
        new StreamObserver<>() {
          @Override
          public void onNext(PingResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("pong", ref.get().getMessage());
  }

  @Test
  void validateEntityUpgradeMappingsReturnsCompatibilityPayload() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityUpgradeValidationService validationService =
        Mockito.mock(EntityUpgradeValidationService.class);
    var meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    Mockito.when(validationService.validateEntityUpgradeMappings(1L, 55L, 11L, "remap-1"))
        .thenReturn(
            new net.firedevops.firemud.entitymanagement.dto.EntityUpgradeValidationResultDto(
                List.of("S3"),
                List.of("room_ground_inventory", "item_instances"),
                false,
                "COMPATIBLE",
                false,
                List.of(),
                "remap-1"));
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            validationService,
            attestationService(),
            meterRegistry);

    AtomicReference<ValidateEntityUpgradeMappingsResponse> ref = new AtomicReference<>();
    service.validateEntityUpgradeMappings(
        ValidateEntityUpgradeMappingsRequest.newBuilder()
            .setTenantId("1")
            .setSourceGameInstanceId("55")
            .setTargetVersionId("11")
            .setRemapSetId("remap-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ValidateEntityUpgradeMappingsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals(
        net.firedevops.firemud.entitymanagement.v1.UpgradeValidationResult
            .UPGRADE_VALIDATION_RESULT_COMPATIBLE,
        ref.get().getResult());
    assertEquals("remap-1", ref.get().getRemapSetId());
    assertEquals(2, ref.get().getCheckedFamiliesCount());
  }

  @Test
  void validateEntityUpgradeMappingsRejectsZeroSourceGameInstanceIdBeforeValidation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityUpgradeValidationService validationService =
        Mockito.mock(EntityUpgradeValidationService.class);
    var meterRegistry = new SimpleMeterRegistry();
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            validationService,
            attestationService(),
            meterRegistry);

    AtomicReference<ValidateEntityUpgradeMappingsResponse> ref = new AtomicReference<>();
    service.validateEntityUpgradeMappings(
        ValidateEntityUpgradeMappingsRequest.newBuilder()
            .setTenantId("1")
            .setSourceGameInstanceId("0")
            .setTargetVersionId("11")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ValidateEntityUpgradeMappingsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("sourceGameInstanceId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(validationService);
  }

  @Test
  void listContainerContentsReturnsMappedItems() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            containerService.listContainerContents(
                1L,
                7L,
                10L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                Pageable.unpaged()))
        .thenReturn(
            new org.springframework.data.domain.PageImpl<>(
                java.util.List.of(
                    new net.firedevops.firemud.entitymanagement.dto.ContainerContentEntryDto(
                        1L, 7L, 10L, 11L, "Torch", "A small torch", 2, null, null))));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<ListContainerContentsResponse> ref = new AtomicReference<>();
    service.listContainerContents(
        ListContainerContentsRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListContainerContentsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals(1, ref.get().getItemsCount());
    assertEquals("Torch", ref.get().getItems(0).getItemName());
    assertEquals("10", ref.get().getItems(0).getContainerInstanceId());
  }

  @Test
  void listContainerContentsRejectsZeroContainerInstanceIdBeforeLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<ListContainerContentsResponse> ref = new AtomicReference<>();
    service.listContainerContents(
        ListContainerContentsRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("0")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListContainerContentsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("containerInstanceId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(containerService);
  }

  @Test
  void listRoomGroundInventoryReturnsMappedItems() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(inventoryService.listRoomGroundItems(1L, "GI-1", "R-1", Pageable.unpaged()))
        .thenReturn(
            new org.springframework.data.domain.PageImpl<>(
                java.util.List.of(
                    new net.firedevops.firemud.entitymanagement.dto.RoomGroundInventoryEntryDto(
                        1L, "GI-1", "R-1", 11L, "Torch", "A small torch", 2, null, null, null))));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<ListRoomGroundInventoryResponse> ref = new AtomicReference<>();
    service.listRoomGroundInventory(
        ListRoomGroundInventoryRequest.newBuilder()
            .setTenantId("1")
            .setGameInstanceId("GI-1")
            .setRoomInstanceId("R-1")
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomGroundInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals(1, ref.get().getItemsCount());
    assertEquals("Torch", ref.get().getItems(0).getItemName());
    assertEquals(2, ref.get().getItems(0).getQuantity());
  }

  @Test
  void listRoomGroundInventoryRejectsZeroTenantIdBeforeLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<ListRoomGroundInventoryResponse> ref = new AtomicReference<>();
    service.listRoomGroundInventory(
        ListRoomGroundInventoryRequest.newBuilder()
            .setTenantId("0")
            .setGameInstanceId("GI-1")
            .setRoomInstanceId("R-1")
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomGroundInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
  }

  @Test
  void listRoomGroundInventoryRejectsBlankRoomInstanceIdBeforeAttestation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            new SimpleMeterRegistry());

    AtomicReference<ListRoomGroundInventoryResponse> ref = new AtomicReference<>();
    service.listRoomGroundInventory(
        ListRoomGroundInventoryRequest.newBuilder()
            .setTenantId("1")
            .setGameInstanceId("GI-1")
            .setRoomInstanceId("   ")
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomGroundInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("roomInstanceId must be specified", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService, attestationService);
  }

  @Test
  void listRoomGroundInventoryRejectsLegacyRuntimeRoomIdBeforeAttestation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            new SimpleMeterRegistry());

    AtomicReference<ListRoomGroundInventoryResponse> ref = new AtomicReference<>();
    service.listRoomGroundInventory(
        ListRoomGroundInventoryRequest.newBuilder()
            .setTenantId("1")
            .setGameInstanceId("GI-1")
            .setRoomInstanceId("room-1")
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomGroundInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals(
        "roomInstanceId must be a runtime room id like R-1021", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService, attestationService);
  }

  @Test
  void putItemIntoContainerReturnsMappedItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            containerService.putItemIntoContainer(
                1L,
                7L,
                10L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                11L,
                null,
                null,
                2,
                "effect-put-1",
                "41"))
        .thenReturn(
            new net.firedevops.firemud.entitymanagement.dto.ContainerContentEntryDto(
                1L, 7L, 10L, 11L, "Torch", "A small torch", 2, null, null));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PutItemIntoContainerResponse> ref = new AtomicReference<>();
    service.putItemIntoContainer(
        PutItemIntoContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setQuantity(2)
            .setEffectId("effect-put-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PutItemIntoContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    ContainerItem item = ref.get().getContainerItem();
    assertEquals("Torch", item.getItemName());
    assertEquals(2, item.getQuantity());
    assertEquals("10", item.getContainerInstanceId());
  }

  @Test
  void putItemIntoContainerPassesExplicitItemInstanceId() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            containerService.putItemIntoContainer(
                1L,
                7L,
                10L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                11L,
                44L,
                null,
                1,
                "effect-put-2",
                "41"))
        .thenReturn(
            new net.firedevops.firemud.entitymanagement.dto.ContainerContentEntryDto(
                1L, 7L, 10L, 11L, "Torch", "A small torch", 1, 44L, "torch44"));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PutItemIntoContainerResponse> ref = new AtomicReference<>();
    service.putItemIntoContainer(
        PutItemIntoContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setQuantity(1)
            .setItemInstanceId("44")
            .setEffectId("effect-put-2")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PutItemIntoContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    ContainerItem item = ref.get().getContainerItem();
    assertEquals("Torch", item.getItemName());
    assertEquals("44", item.getItemInstanceId());
    assertEquals("torch44", item.getVisibleRef());
  }

  @Test
  void putItemIntoContainerRejectsMalformedItemInstanceIdBeforeMutation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<PutItemIntoContainerResponse> ref = new AtomicReference<>();
    service.putItemIntoContainer(
        PutItemIntoContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setItemInstanceId("bad")
            .setQuantity(1)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PutItemIntoContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("itemInstanceId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(containerService);
  }

  @Test
  void putItemIntoContainerRejectsZeroQuantityBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    PutItemIntoContainerResponse replayed =
        PutItemIntoContainerResponse.newBuilder()
            .setContainerItem(
                net.firedevops.firemud.entitymanagement.v1.ContainerItem.newBuilder()
                    .setItemId("11")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-qty-3"),
                Mockito.eq("PutItemIntoContainer"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<PutItemIntoContainerResponse> ref = new AtomicReference<>();
    service.putItemIntoContainer(
        PutItemIntoContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setQuantity(0)
            .setEffectId("effect-qty-3")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PutItemIntoContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("quantity must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(containerService);
    verifyNoInteractions(replayService);
  }

  @Test
  void takeItemFromContainerReturnsMappedInventoryItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            containerService.takeItemFromContainer(
                1L,
                7L,
                10L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                11L,
                null,
                null,
                1,
                "effect-take-1",
                "41"))
        .thenReturn(
            new net.firedevops.firemud.entitymanagement.dto.InventoryEntryDto(
                1L, 7L, 11L, "Torch", "A small torch", 1, null, null, null));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<TakeItemFromContainerResponse> ref = new AtomicReference<>();
    service.takeItemFromContainer(
        TakeItemFromContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setQuantity(1)
            .setEffectId("effect-take-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(TakeItemFromContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Torch", ref.get().getInventoryItem().getItemName());
  }

  @Test
  void takeItemFromContainerPassesExplicitItemInstanceId() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            containerService.takeItemFromContainer(
                1L,
                7L,
                10L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                11L,
                44L,
                null,
                1,
                "effect-take-2",
                "41"))
        .thenReturn(
            new net.firedevops.firemud.entitymanagement.dto.InventoryEntryDto(
                1L, 7L, 11L, "Torch", "A small torch", 1, 44L, null, "torch44"));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<TakeItemFromContainerResponse> ref = new AtomicReference<>();
    service.takeItemFromContainer(
        TakeItemFromContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setItemInstanceId("44")
            .setQuantity(1)
            .setEffectId("effect-take-2")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(TakeItemFromContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Torch", ref.get().getInventoryItem().getItemName());
    assertEquals("44", ref.get().getInventoryItem().getItemInstanceId());
    assertEquals("torch44", ref.get().getInventoryItem().getVisibleRef());
  }

  @Test
  void takeItemFromContainerRejectsZeroQuantityBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    TakeItemFromContainerResponse replayed =
        TakeItemFromContainerResponse.newBuilder()
            .setInventoryItem(
                net.firedevops.firemud.entitymanagement.v1.InventoryItem.newBuilder()
                    .setItemId("11")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-qty-4"),
                Mockito.eq("TakeItemFromContainer"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<TakeItemFromContainerResponse> ref = new AtomicReference<>();
    service.takeItemFromContainer(
        TakeItemFromContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setContainerInstanceId("10")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("11")
            .setQuantity(0)
            .setEffectId("effect-qty-4")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(TakeItemFromContainerResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("quantity must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(containerService);
    verifyNoInteractions(replayService);
  }

  @Test
  void listRoomEntitiesAllowsInternalServiceReadPath() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    Mockito.when(roomEntityService.listEntities(1L, "2", "R-3"))
        .thenReturn(
            List.of(
                new RoomEntityDto(
                    "entity-1",
                    "Lantern",
                    EntityType.ITEM,
                    null,
                    List.of(),
                    0,
                    ReloadHint.STABLE,
                    true,
                    null)));
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            meterRegistry);

    AtomicReference<ListRoomEntitiesResponse> ref = new AtomicReference<>();
    service.listRoomEntities(
        ListRoomEntitiesRequest.newBuilder()
            .setTenantId("1")
            .setRoomInstance(
                net.firedevops.firemud.shared.v1.RoomInstanceRef.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("2")
                    .setRoomInstanceId("R-3")
                    .build())
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomEntitiesResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertNotNull(ref.get());
    assertEquals(false, ref.get().hasError());
    assertEquals(1, ref.get().getEntitiesCount());
    assertEquals("Lantern", ref.get().getEntities(0).getDisplayName());
  }

  @Test
  void listRoomEntitiesRejectsMismatchedTenantIdsBeforeAttestationAndLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            new SimpleMeterRegistry());

    AtomicReference<ListRoomEntitiesResponse> ref = new AtomicReference<>();
    service.listRoomEntities(
        ListRoomEntitiesRequest.newBuilder()
            .setTenantId("1")
            .setRoomInstance(
                net.firedevops.firemud.shared.v1.RoomInstanceRef.newBuilder()
                    .setTenantId("2")
                    .setGameInstanceId("3")
                    .setRoomInstanceId("R-4")
                    .build())
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListRoomEntitiesResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must match roomInstance.tenantId", ref.get().getError().getMessage());
    verifyNoInteractions(roomEntityService, attestationService);
  }

  @Test
  void cleanupRuntimeInstanceRejectsZeroTenantIdBeforeCleanup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    RuntimeInstanceCleanupService runtimeInstanceCleanupService =
        Mockito.mock(RuntimeInstanceCleanupService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            runtimeInstanceCleanupService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            Mockito.mock(
                net.firedevops.firemud.entitymanagement.service.EntityTemplateReferenceService
                    .class),
            attestationService(),
            new SimpleMeterRegistry(),
            new EffectPayloadParser(new ObjectMapper()));

    AtomicReference<net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceResponse> ref =
        new AtomicReference<>();
    service.cleanupRuntimeInstance(
        net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceRequest.newBuilder()
            .setTenantId("0")
            .setGameInstanceId("GI-1")
            .setTerminationRequestId("term-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(
              net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(runtimeInstanceCleanupService);
  }

  @Test
  void autowiredConstructorDelegatesCleanupToInjectedRuntimeService() {
    RuntimeInstanceCleanupService runtimeInstanceCleanupService =
        Mockito.mock(RuntimeInstanceCleanupService.class);
    Mockito.when(runtimeInstanceCleanupService.cleanupRuntimeInstance(1L, "GI-1", "termination-1"))
        .thenReturn(new RuntimeInstanceCleanupResultDto(4L, 3L, 2L, 1L));
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    try {
      EntityManagementGrpcService service =
          new EntityManagementGrpcService(
              Mockito.mock(PingService.class),
              Mockito.mock(CharacterService.class),
              Mockito.mock(ActorStateService.class),
              Mockito.mock(ActorConditionMutationService.class),
              Mockito.mock(EntityDraftDesignDigestService.class),
              Mockito.mock(EquipmentService.class),
              Mockito.mock(InventoryService.class),
              Mockito.mock(ContainerService.class),
              Mockito.mock(RoomEntityService.class),
              runtimeInstanceCleanupService,
              effectReplayService(),
              Mockito.mock(EntityUpgradeValidationService.class),
              Mockito.mock(EntityTemplateReferenceService.class),
              attestationService(),
              new SimpleMeterRegistry(),
              new EffectPayloadParser(new ObjectMapper()),
              TEST_NAMESPACE);

      AtomicReference<net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceResponse>
          ref = new AtomicReference<>();
      service.cleanupRuntimeInstance(
          net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceRequest.newBuilder()
              .setTenantId("1")
              .setGameInstanceId("GI-1")
              .setTerminationRequestId("termination-1")
              .build(),
          new StreamObserver<>() {
            @Override
            public void onNext(
                net.firedevops.firemud.entitymanagement.v1.CleanupRuntimeInstanceResponse value) {
              ref.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
          });

      assertEquals(4L, ref.get().getDeletedRoomGroundEntries());
      assertEquals(3L, ref.get().getDeletedItemStacks());
      assertEquals(2L, ref.get().getDeletedItemInstances());
      assertEquals(1L, ref.get().getDeletedContainerInstances());
      verify(runtimeInstanceCleanupService).cleanupRuntimeInstance(1L, "GI-1", "termination-1");
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void queryInventoryRejectsNonInternalGameplayCaller() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext("test-account", List.of(), Map.of("9", List.of("tenantAdmin")));
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<QueryInventoryResponse> ref = new AtomicReference<>();
    service.queryInventory(
        QueryInventoryRequest.newBuilder().setTenantId("1").setCharacterId("7").build(),
        new StreamObserver<>() {
          @Override
          public void onNext(QueryInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("SESSION_ATTESTATION_INVALID", ref.get().getError().getCode());
    assertEquals(
        1.0,
        meterRegistry
            .get("grpc.app_error")
            .tag("code", "SESSION_ATTESTATION_INVALID")
            .counter()
            .count());
  }

  @Test
  void pingValidationErrorReturnsErrorDetail() {
    PingService pingService = Mockito.mock(PingService.class);
    Mockito.when(pingService.ping()).thenThrow(new IllegalArgumentException("bad"));
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PingResponse> ref = new AtomicReference<>();
    service.ping(
        PingRequest.getDefaultInstance(),
        new StreamObserver<>() {
          @Override
          public void onNext(PingResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
  }

  @Test
  void pingUnexpectedErrorReturnsInternal() {
    PingService pingService = Mockito.mock(PingService.class);
    Mockito.when(pingService.ping()).thenThrow(new RuntimeException("boom"));
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PingResponse> ref = new AtomicReference<>();
    service.ping(
        PingRequest.getDefaultInstance(),
        new StreamObserver<>() {
          @Override
          public void onNext(PingResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertNotNull(ref.get());
    assertEquals("INTERNAL", ref.get().getError().getCode());
  }

  @Test
  void listCharactersByAccountAllowsConfiguredAccountAndGameSessionWorkloadPeers() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    Mockito.when(
            characterService.listForGameplayScope(
                1L,
                ORDINARY_OWNER,
                "44",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                Pageable.unpaged()))
        .thenReturn(
            new org.springframework.data.domain.PageImpl<>(
                List.of(
                    new net.firedevops.firemud.entitymanagement.dto.CharacterDto(
                        17L,
                        1L,
                        ORDINARY_OWNER,
                        "ordinary",
                        net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                            .PLAYABLE_STATE_SCOPE_SHARED,
                        1,
                        0,
                        10,
                        10,
                        10,
                        10,
                        100,
                        50))));
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    ListCharactersByAccountRequest request =
        characterRosterRequest("1", ORDINARY_OWNER.toString(), "44");
    SessionContext.clear();

    for (String caller : List.of("account-service", "game-session-service")) {
      ListCharactersByAccountResponse response =
          invokeCharacterRosterWithPeer(service, request, peer(caller));
      assertEquals(false, response.hasError());
      assertEquals(ORDINARY_OWNER.toString(), response.getCharacters(0).getAccountId());
    }

    verify(characterService, org.mockito.Mockito.times(2))
        .listForGameplayScope(
            1L,
            ORDINARY_OWNER,
            "44",
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_SHARED,
            Pageable.unpaged());
  }

  @Test
  void listCharactersByAccountRejectsMissingWrongAndOutOfNamespaceWorkloadPeers() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    ListCharactersByAccountRequest request =
        characterRosterRequest("1", ORDINARY_OWNER.toString(), "44");
    SessionContext.clear();

    assertEquals("PERMISSION_DENIED", invokeCharacterRoster(service, request).getError().getCode());
    assertEquals(
        "PERMISSION_DENIED",
        invokeCharacterRosterWithPeer(service, request, peer("game-design-service"))
            .getError()
            .getCode());
    assertEquals(
        "PERMISSION_DENIED",
        invokeCharacterRosterWithPeer(
                service, request, peer("other-namespace", "game-session-service"))
            .getError()
            .getCode());

    verifyNoInteractions(characterService);
  }

  @Test
  void listCharactersByAccountRequiresCertificateEvenWhenInternalJwtIsPresent() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    ListCharactersByAccountRequest request =
        characterRosterRequest("1", ORDINARY_OWNER.toString(), "44");
    SessionContext.setContext(null, List.of(), Map.of(), true, "game-session-service", "test");

    try {
      ListCharactersByAccountResponse response = invokeCharacterRoster(service, request);

      assertEquals("PERMISSION_DENIED", response.getError().getCode());
      verifyNoInteractions(characterService);
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void listCharactersByAccountDeniesAuthenticatedCallerContextEvenWithWorkloadCertificate() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    ListCharactersByAccountRequest request =
        characterRosterRequest("1", ORDINARY_OWNER.toString(), "44");
    SessionContext.setContext("99", List.of(), Map.of());

    try {
      ListCharactersByAccountResponse response =
          invokeCharacterRosterWithPeer(service, request, peer("game-session-service"));

      assertEquals("PERMISSION_DENIED", response.getError().getCode());
      verifyNoInteractions(characterService);
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void missingOrInvalidWorkloadNamespaceDeniesCharacterRosterRead() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ListCharactersByAccountRequest request =
        characterRosterRequest("1", ORDINARY_OWNER.toString(), "44");
    SessionContext.clear();

    for (String workloadNamespace : new String[] {null, "", " ", "not a namespace"}) {
      EntityManagementGrpcService service =
          characterRosterService(characterService, workloadNamespace);
      ListCharactersByAccountResponse response =
          invokeCharacterRosterWithPeer(service, request, peer("game-session-service"));
      assertEquals("PERMISSION_DENIED", response.getError().getCode());
    }

    verifyNoInteractions(characterService);
  }

  @Test
  void listCharactersInvalidAccountIdReturnsErrorDetail() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    SessionContext.clear();

    for (String invalid :
        List.of(
            "bad",
            "1",
            "00000000-0000-0000-0000-000000000000",
            "11111111-1111-4111-8111-11111111111A",
            " " + ORDINARY_OWNER)) {
      ListCharactersByAccountResponse response =
          invokeCharacterRosterWithPeer(
              service, characterRosterRequest("1", invalid, "44"), peer("game-session-service"));
      assertEquals("INVALID_ARGUMENT", response.getError().getCode());
    }
    verifyNoInteractions(characterService);
  }

  @Test
  void listCharactersRejectsZeroTenantIdBeforeLookup() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    SessionContext.clear();

    ListCharactersByAccountResponse response =
        invokeCharacterRosterWithPeer(
            service, characterRosterRequest("0", "1", "44"), peer("game-session-service"));

    assertEquals("INVALID_ARGUMENT", response.getError().getCode());
    assertEquals("tenantId must be positive", response.getError().getMessage());
    verifyNoInteractions(characterService);
  }

  @Test
  void findCharacterByNameRejectsZeroTenantIdBeforeAttestation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            new SimpleMeterRegistry());

    AtomicReference<net.firedevops.firemud.entitymanagement.v1.FindCharacterByNameResponse> ref =
        new AtomicReference<>();
    service.findCharacterByName(
        net.firedevops.firemud.entitymanagement.v1.FindCharacterByNameRequest.newBuilder()
            .setTenantId("0")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setName("Ember")
            .setSessionAttestation("probe")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(
              net.firedevops.firemud.entitymanagement.v1.FindCharacterByNameResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(characterService, attestationService);
  }

  @Test
  void createCharacterRejectsZeroAccountIdBeforeCreate() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<net.firedevops.firemud.entitymanagement.v1.CreateCharacterResponse> ref =
        new AtomicReference<>();
    service.createCharacter(
        net.firedevops.firemud.entitymanagement.v1.CreateCharacterRequest.newBuilder()
            .setTenantId("1")
            .setAccountId("0")
            .setGameInstanceId("44")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setName("Ember")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(
              net.firedevops.firemud.entitymanagement.v1.CreateCharacterResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("Malformed claim: accountId", ref.get().getError().getMessage());
    verifyNoInteractions(characterService);
  }

  @Test
  void createCharacterDeniesValidSharedAndIsolatedRequestsBeforeAllocation() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service =
        newService(
            Mockito.mock(PingService.class),
            characterService,
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(RoomEntityService.class),
            new SimpleMeterRegistry());

    for (var scope :
        List.of(
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_SHARED,
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_ISOLATED)) {
      AtomicReference<net.firedevops.firemud.entitymanagement.v1.CreateCharacterResponse> ref =
          new AtomicReference<>();
      service.createCharacter(
          net.firedevops.firemud.entitymanagement.v1.CreateCharacterRequest.newBuilder()
              .setTenantId("1")
              .setAccountId(ORDINARY_OWNER.toString())
              .setGameInstanceId("44")
              .setPlayableStateScope(scope)
              .setName("Ember")
              .build(),
          new StreamObserver<>() {
            @Override
            public void onNext(
                net.firedevops.firemud.entitymanagement.v1.CreateCharacterResponse value) {
              ref.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
          });

      assertEquals("FAILED_PRECONDITION", ref.get().getError().getCode());
      assertEquals(
          "Character creation is unavailable until owner protections are implemented.",
          ref.get().getError().getMessage());
    }

    verifyNoInteractions(characterService);
  }

  @Test
  void listCharactersRejectsMalformedCurrentAccountClaimWithoutTenantAccess() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    try {
      SessionContext.setContext("not-a-long", List.of(), Map.of());

      ListCharactersByAccountResponse response =
          invokeCharacterRosterWithPeer(
              service, characterRosterRequest("1", "44", "44"), peer("game-session-service"));

      assertEquals("PERMISSION_DENIED", response.getError().getCode());
      verifyNoInteractions(characterService);
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void listCharactersUnexpectedErrorReturnsInternal() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    Mockito.when(
            characterService.listForGameplayScope(
                1L,
                ORDINARY_OWNER,
                "44",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                Pageable.unpaged()))
        .thenThrow(new RuntimeException("boom"));
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    SessionContext.clear();

    ListCharactersByAccountResponse response =
        invokeCharacterRosterWithPeer(
            service,
            characterRosterRequest("1", ORDINARY_OWNER.toString(), "44"),
            peer("game-session-service"));

    assertNotNull(response);
    assertEquals("INTERNAL", response.getError().getCode());
  }

  @Test
  void listCharactersMissingTenantIdReturnsErrorDetail() {
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityManagementGrpcService service = characterRosterService(characterService, TEST_NAMESPACE);
    SessionContext.clear();

    ListCharactersByAccountResponse response =
        invokeCharacterRosterWithPeer(
            service,
            ListCharactersByAccountRequest.newBuilder()
                .setAccountId("1")
                .setGameInstanceId("44")
                .setPlayableStateScope(
                    net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                        .PLAYABLE_STATE_SCOPE_SHARED)
                .build(),
            peer("game-session-service"));

    assertEquals("INVALID_ARGUMENT", response.getError().getCode());
  }

  @Test
  void updateEntityRequiresResolvedPlayableStateScope() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    Mockito.when(
            characterService.updateEntity(
                1L,
                7L,
                "44",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED))
        .thenReturn(true);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<net.firedevops.firemud.entitymanagement.v1.UpdateEntityResponse> ref =
        new AtomicReference<>();
    service.updateEntity(
        net.firedevops.firemud.entitymanagement.v1.UpdateEntityRequest.newBuilder()
            .setTenantId("1")
            .setEntityId("7")
            .setGameInstanceId("44")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(
              net.firedevops.firemud.entitymanagement.v1.UpdateEntityResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertNotNull(ref.get());
    assertEquals(true, ref.get().getSuccess());
    verify(characterService)
        .updateEntity(
            1L,
            7L,
            "44",
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_ISOLATED);
  }

  @Test
  void updateEntityRejectsZeroEntityIdBeforeUpdate() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<net.firedevops.firemud.entitymanagement.v1.UpdateEntityResponse> ref =
        new AtomicReference<>();
    service.updateEntity(
        net.firedevops.firemud.entitymanagement.v1.UpdateEntityRequest.newBuilder()
            .setTenantId("1")
            .setEntityId("0")
            .setGameInstanceId("44")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(
              net.firedevops.firemud.entitymanagement.v1.UpdateEntityResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("entityId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(characterService);
  }

  @Test
  void queryInventoryReturnsItemsWithMetadata() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.InventoryEntryDto(
            1L, 7L, 99L, "Torch", "A small torch", 2, 55L, 55L, "torch12");
    Mockito.when(
            inventoryService.listInventory(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                Pageable.unpaged()))
        .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of(dto)));
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<QueryInventoryResponse> ref = new AtomicReference<>();
    service.queryInventory(
        QueryInventoryRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(QueryInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Torch", ref.get().getItems(0).getItemName());
    assertEquals(2, ref.get().getItems(0).getQuantity());
    assertEquals("55", ref.get().getItems(0).getContainerInstanceId());
    assertEquals("torch12", ref.get().getItems(0).getVisibleRef());
  }

  @Test
  void queryInventoryRejectsGameplayAttestationMissingRoutingBundle() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    GameplaySessionAttestationService attestationService = attestationService();
    Mockito.doThrow(
            new GameplaySessionAttestationException(
                "SESSION_ATTESTATION_INVALID",
                "Gameplay session attestation is missing pointerVersion"))
        .when(attestationService)
        .requireAdmittedRoutingBundle(Mockito.any());
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(ActorStateService.class),
            Mockito.mock(ActorConditionMutationService.class),
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            Mockito.mock(EntityMutationEffectReplayService.class),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            meterRegistry);

    AtomicReference<QueryInventoryResponse> ref = new AtomicReference<>();
    service.queryInventory(
        QueryInventoryRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(QueryInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("SESSION_ATTESTATION_INVALID", ref.get().getError().getCode());
  }

  @Test
  void queryInventoryRejectsZeroCharacterIdBeforeInventoryLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<QueryInventoryResponse> ref = new AtomicReference<>();
    service.queryInventory(
        QueryInventoryRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("0")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(QueryInventoryResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("characterId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
  }

  @Test
  void queryActorStateReturnsResourcesAndActiveConditions() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    var actorState =
        new ActorStateDto(
            1L,
            "99",
            7L,
            List.of(new ActorResourceStateDto("health", 65L, 90L, 80L, "INTEGER", "EFFECT", "e1")),
            List.of(
                new ActorConditionStateDto(
                    "poisoned",
                    2,
                    "EFFECT",
                    "e1",
                    Instant.parse("2026-04-24T00:00:00Z"),
                    Instant.parse("2026-04-24T00:00:30Z"),
                    "{\"damage_per_tick\":3}")));
    Mockito.when(
            actorStateService.queryActorState(
                1L,
                7L,
                "99",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED))
        .thenReturn(actorState);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<QueryActorStateResponse> ref = new AtomicReference<>();
    service.queryActorState(
        QueryActorStateRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<QueryActorStateResponse>() {
          @Override
          public void onNext(QueryActorStateResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("99", ref.get().getGameInstanceId());
    assertEquals("health", ref.get().getResources(0).getStatKey());
    assertEquals(65L, ref.get().getResources(0).getCurrentValue());
    assertEquals(90L, ref.get().getResources(0).getMaxValue());
    assertEquals("poisoned", ref.get().getActiveConditions(0).getConditionKey());
    assertEquals("2026-04-24T00:00:30Z", ref.get().getActiveConditions(0).getExpiresAt());
  }

  @Test
  void queryActorStateRejectsMalformedCharacterIdBeforeActorStateLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService(),
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<QueryActorStateResponse> ref = new AtomicReference<>();
    service.queryActorState(
        QueryActorStateRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("bad")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(QueryActorStateResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("characterId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(actorStateService);
  }

  private EntityManagementGrpcService mutationDigestService(
      EntityMutationEffectReplayService replay, GameplaySessionAttestationService attestations) {
    return new EntityManagementGrpcService(
        Mockito.mock(PingService.class),
        Mockito.mock(CharacterService.class),
        Mockito.mock(EntityDraftDesignDigestService.class),
        Mockito.mock(EquipmentService.class),
        Mockito.mock(InventoryService.class),
        Mockito.mock(ContainerService.class),
        Mockito.mock(RoomEntityService.class),
        replay,
        Mockito.mock(EntityUpgradeValidationService.class),
        attestations,
        new SimpleMeterRegistry());
  }

  private void assertMutationDigests(EntityMutationEffectReplayService replay, String operation) {
    ArgumentCaptor<String> digest = ArgumentCaptor.forClass(String.class);
    verify(replay, Mockito.times(4))
        .execute(eq(1L), eq("effect-1"), eq(operation), digest.capture(), any(), any());
    List<String> digests = digest.getAllValues();
    assertTrue(digests.stream().allMatch(value -> value != null && !value.isBlank()));
    assertEquals(digests.get(0), digests.get(1), "Identical retry");
    assertEquals(digests.get(0), digests.get(2), "Renewed attestation with the same claims");
    assertNotEquals(digests.get(0), digests.get(3), "Changed mutation under the same effect ID");
  }

  @Test
  void containerTransfersBindTheAttestedRoomButAllowTokenRenewal() {
    var replay = Mockito.mock(EntityMutationEffectReplayService.class);
    Mockito.when(
            replay.execute(
                eq(1L),
                eq("effect-1"),
                eq("PutItemIntoContainer"),
                Mockito.anyString(),
                any(),
                any()))
        .thenReturn(PutItemIntoContainerResponse.getDefaultInstance());
    Mockito.when(
            replay.execute(
                eq(1L),
                eq("effect-1"),
                eq("TakeItemFromContainer"),
                Mockito.anyString(),
                any(),
                any()))
        .thenReturn(TakeItemFromContainerResponse.getDefaultInstance());
    var attestations = attestationService();
    Mockito.when(attestations.requireValid("moved")).thenReturn(attestationClaims("7", "R-2"));
    var service = mutationDigestService(replay, attestations);
    var put =
        PutItemIntoContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setContainerInstanceId("10")
            .setItemId("11")
            .setQuantity(1)
            .setEffectId("effect-1");
    var take =
        TakeItemFromContainerRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setContainerInstanceId("10")
            .setItemId("11")
            .setQuantity(1)
            .setEffectId("effect-1");
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    try {
      for (String token : List.of("original", "original", "renewed", "moved")) {
        service.putItemIntoContainer(put.setSessionAttestation(token).build(), Mockito.mock());
        service.takeItemFromContainer(take.setSessionAttestation(token).build(), Mockito.mock());
      }
      assertMutationDigests(replay, "PutItemIntoContainer");
      assertMutationDigests(replay, "TakeItemFromContainer");
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void applyActorConditionDigestBindsCharacter() {
    var replay = Mockito.mock(EntityMutationEffectReplayService.class);
    Mockito.when(
            replay.execute(
                eq(1L),
                eq("effect-1"),
                eq("ApplyActorCondition"),
                Mockito.anyString(),
                any(),
                any()))
        .thenReturn(ApplyActorConditionResponse.getDefaultInstance());
    var attestations = attestationService();
    Mockito.when(attestations.requireValid("actor-8")).thenReturn(attestationClaims("8"));
    var service = mutationDigestService(replay, attestations);
    var request =
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .setEffectPayloadJson("{\"modifiers\":[]}")
            .build();

    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    try {
      service.applyActorCondition(request, Mockito.mock());
      service.applyActorCondition(request, Mockito.mock());
      service.applyActorCondition(
          request.toBuilder().setSessionAttestation("renewed").build(), Mockito.mock());
      service.applyActorCondition(
          request.toBuilder().setCharacterId("8").setSessionAttestation("actor-8").build(),
          Mockito.mock());
      assertMutationDigests(replay, "ApplyActorCondition");
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void applyActorConditionPersistsGameplayAttestedCondition() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    Mockito.when(
            effectReplayService.execute(
                Mockito.anyLong(),
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenAnswer(
            invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(4)).get());
    Mockito.when(
            conditionMutationService.applyCondition(
                1L,
                7L,
                "99",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED,
                "blocking",
                1,
                "ACTION_STATE",
                "effect-1",
                Instant.parse("2026-04-24T00:00:05Z"),
                "{\"modifiers\":[]}"))
        .thenReturn(
            new ActorConditionStateDto(
                "blocking",
                1,
                "ACTION_STATE",
                "effect-1",
                Instant.parse("2026-04-24T00:00:00Z"),
                Instant.parse("2026-04-24T00:00:05Z"),
                "{\"modifiers\":[]}"));
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .setExpiresAt("2026-04-24T00:00:05Z")
            .setEffectPayloadJson("{\"modifiers\":[]}")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("blocking", ref.get().getActiveCondition().getConditionKey());
    assertEquals("2026-04-24T00:00:05Z", ref.get().getActiveCondition().getExpiresAt());
    verify(conditionMutationService)
        .applyCondition(
            1L,
            7L,
            "99",
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_ISOLATED,
            "blocking",
            1,
            "ACTION_STATE",
            "effect-1",
            Instant.parse("2026-04-24T00:00:05Z"),
            "{\"modifiers\":[]}");
    verify(effectReplayService)
        .execute(eq(1L), eq("effect-1"), eq("ApplyActorCondition"), any(), any(), any());
  }

  @Test
  void applyActorConditionReplaysStoredResponseWithoutInvokingMutationService() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    ApplyActorConditionResponse replayed =
        ApplyActorConditionResponse.newBuilder()
            .setActiveCondition(
                net.firedevops.firemud.entitymanagement.v1.ActorConditionState.newBuilder()
                    .setConditionKey("blocking")
                    .setSourceType("ACTION_STATE")
                    .setSourceId("effect-1")
                    .setStartedAt("2026-04-24T00:00:00Z")
                    .setExpiresAt("2026-04-24T00:00:05Z")
                    .setEffectPayloadJson("{\"modifiers\":[]}")
                    .build())
            .build();
    Mockito.when(
            effectReplayService.execute(
                Mockito.eq(1L),
                Mockito.eq("effect-1"),
                Mockito.eq("ApplyActorCondition"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .setExpiresAt("2026-04-24T00:00:05Z")
            .setEffectPayloadJson("{\"modifiers\":[]}")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("blocking", ref.get().getActiveCondition().getConditionKey());
    verify(conditionMutationService, never())
        .applyCondition(
            Mockito.anyLong(),
            Mockito.anyLong(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString(),
            Mockito.anyInt(),
            Mockito.anyString(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString());
  }

  @Test
  void applyActorConditionRejectsMalformedEffectPayloadBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(ContainerService.class),
            Mockito.mock(RoomEntityService.class),
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .setEffectPayloadJson("{\"effects\":[]}")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void applyActorConditionRejectsZeroTenantIdBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("0")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void applyActorConditionRejectsMalformedExpiresAtBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .setExpiresAt("not-an-instant")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("expiresAt must be ISO-8601", ref.get().getError().getMessage());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void applyActorConditionRejectsBlankConditionKeyBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("   ")
            .setStackCount(1)
            .setSourceType("ACTION_STATE")
            .setSourceId("effect-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("conditionKey must be specified", ref.get().getError().getMessage());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void applyActorConditionRejectsBlankSourceTypeBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setStackCount(1)
            .setSourceType("   ")
            .setSourceId("effect-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("sourceType must be specified", ref.get().getError().getMessage());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void applyActorConditionRejectsBlankSourceIdBeforeReplayExecution() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    ActorStateService actorStateService = Mockito.mock(ActorStateService.class);
    ActorConditionMutationService conditionMutationService =
        Mockito.mock(ActorConditionMutationService.class);
    EntityMutationEffectReplayService effectReplayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            actorStateService,
            conditionMutationService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            Mockito.mock(EquipmentService.class),
            Mockito.mock(InventoryService.class),
            Mockito.mock(ContainerService.class),
            Mockito.mock(RoomEntityService.class),
            effectReplayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<ApplyActorConditionResponse> ref = new AtomicReference<>();
    service.applyActorCondition(
        ApplyActorConditionRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("99")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_ISOLATED)
            .setSessionAttestation("attestation")
            .setConditionKey("blocking")
            .setSourceType("ACTION_STATE")
            .setSourceId("   ")
            .setEffectPayloadJson("{\"modifiers\":[]}")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyActorConditionResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("sourceId must be specified", ref.get().getError().getMessage());
    verifyNoInteractions(conditionMutationService, effectReplayService);
  }

  @Test
  void listEquipmentReturnsEquipmentItems() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.CharacterEquipmentEntryDto(
            1L, 7L, "HEAD", 99L, "Leather Cap", "A small cap", 66L, 66L, "leathercap4");
    Mockito.when(
            equipmentService.listEquipment(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                Pageable.unpaged()))
        .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of(dto)));
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<ListEquipmentResponse> ref = new AtomicReference<>();
    service.listEquipment(
        ListEquipmentRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListEquipmentResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Leather Cap", ref.get().getItems(0).getItemName());
    assertEquals("HEAD", ref.get().getItems(0).getSlot());
    assertEquals("66", ref.get().getItems(0).getContainerInstanceId());
    assertEquals("leathercap4", ref.get().getItems(0).getVisibleRef());
  }

  @Test
  void listEquipmentRejectsMalformedCharacterIdBeforeEquipmentLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<ListEquipmentResponse> ref = new AtomicReference<>();
    service.listEquipment(
        ListEquipmentRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("bad")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListEquipmentResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("characterId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(equipmentService);
  }

  @Test
  void wearEquipmentReturnsEquippedItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.CharacterEquipmentEntryDto(
            1L, 7L, "HEAD", 99L, "Leather Cap", "A small cap", 66L, 66L, "leathercap4");
    Mockito.when(
            equipmentService.wearItem(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                99L,
                null,
                "effect-wear-1",
                "41"))
        .thenReturn(dto);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<WearEquipmentItemResponse> ref = new AtomicReference<>();
    service.wearEquipment(
        WearEquipmentItemRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("99")
            .setEffectId("effect-wear-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(WearEquipmentItemResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Leather Cap", ref.get().getEquipmentItem().getItemName());
    assertEquals("HEAD", ref.get().getEquipmentItem().getSlot());
    assertEquals("66", ref.get().getEquipmentItem().getContainerInstanceId());
  }

  @Test
  void wearEquipmentRejectsZeroItemIdBeforeMutation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            new SimpleMeterRegistry());

    AtomicReference<WearEquipmentItemResponse> ref = new AtomicReference<>();
    service.wearEquipment(
        WearEquipmentItemRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("0")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(WearEquipmentItemResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("itemId must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(equipmentService);
  }

  @Test
  void wearEquipmentRejectsBlankEffectIdBeforeMutation() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EntityDraftDesignDigestService digestService =
        Mockito.mock(EntityDraftDesignDigestService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectRepository effectRepository =
        Mockito.mock(EntityMutationEffectRepository.class);
    EntityMutationEffectReplayService replayService =
        new EntityMutationEffectReplayService(effectRepository, new SimpleMeterRegistry());
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            digestService,
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<WearEquipmentItemResponse> ref = new AtomicReference<>();
    service.wearEquipment(
        WearEquipmentItemRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setItemId("99")
            .setEffectId(" \t ")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(WearEquipmentItemResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals(
        "Effect id is required for replay-guarded mutations", ref.get().getError().getMessage());
    verifyNoInteractions(equipmentService, effectRepository);
  }

  @Test
  void removeEquipmentReturnsRemovedItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.CharacterEquipmentEntryDto(
            1L, 7L, "HEAD", 99L, "Leather Cap", "A small cap", 66L, 66L, "leathercap4");
    Mockito.when(
            equipmentService.removeWornItem(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "HEAD",
                "effect-remove-1",
                "41"))
        .thenReturn(dto);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<RemoveEquipmentResponse> ref = new AtomicReference<>();
    service.removeEquipment(
        RemoveEquipmentRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setSlot("HEAD")
            .setEffectId("effect-remove-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(RemoveEquipmentResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Leather Cap", ref.get().getEquipmentItem().getItemName());
    assertEquals("HEAD", ref.get().getEquipmentItem().getSlot());
    assertEquals("66", ref.get().getEquipmentItem().getContainerInstanceId());
  }

  @Test
  void removeEquipmentRejectsBlankSlotBeforeReplayLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    ContainerService containerService = Mockito.mock(ContainerService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            containerService,
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            new SimpleMeterRegistry());

    AtomicReference<RemoveEquipmentResponse> ref = new AtomicReference<>();
    service.removeEquipment(
        RemoveEquipmentRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setSessionAttestation("attestation")
            .setEffectId("effect-slot-1")
            .setSlot("   ")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(RemoveEquipmentResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("slot must be specified", ref.get().getError().getMessage());
    verifyNoInteractions(equipmentService, replayService);
  }

  @Test
  void pickupItemFromRoomReturnsInventoryItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.InventoryEntryDto(
            1L, 7L, 99L, "Torch", "A small torch", 2, null, null, null);
    Mockito.when(
            inventoryService.pickupItemFromRoom(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                99L,
                null,
                null,
                null,
                1,
                "effect-pickup-1",
                "41"))
        .thenReturn(dto);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<PickupItemFromRoomResponse> ref = new AtomicReference<>();
    service.pickupItemFromRoom(
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-pickup-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PickupItemFromRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Torch", ref.get().getInventoryItem().getItemName());
    assertEquals(2, ref.get().getInventoryItem().getQuantity());
  }

  @Test
  void dropItemToRoomDigestBindsQuantity() {
    var replay = Mockito.mock(EntityMutationEffectReplayService.class);
    Mockito.when(
            replay.execute(
                eq(1L), eq("effect-1"), eq("DropItemToRoom"), Mockito.anyString(), any(), any()))
        .thenReturn(DropItemToRoomResponse.getDefaultInstance());
    var service = mutationDigestService(replay, attestationService());
    var request =
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-1")
            .setSessionAttestation("attestation")
            .build();

    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    try {
      service.dropItemToRoom(request, Mockito.mock());
      service.dropItemToRoom(request, Mockito.mock());
      service.dropItemToRoom(
          request.toBuilder().setSessionAttestation("renewed").build(), Mockito.mock());
      service.dropItemToRoom(request.toBuilder().setQuantity(2).build(), Mockito.mock());
      assertMutationDigests(replay, "DropItemToRoom");
    } finally {
      SessionContext.clear();
    }
  }

  @Test
  void dropItemToRoomReturnsRoomGroundItem() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.RoomGroundInventoryEntryDto(
            1L, "GI-1", "R-1", 99L, "Torch", "A small torch", 1, null, null, null);
    Mockito.when(
            inventoryService.dropItemToRoom(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                99L,
                null,
                null,
                null,
                1,
                "effect-drop-1",
                "41"))
        .thenReturn(dto);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    AtomicReference<DropItemToRoomResponse> ref = new AtomicReference<>();
    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-drop-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("Torch", ref.get().getRoomGroundItem().getItemName());
    assertEquals(1, ref.get().getRoomGroundItem().getQuantity());
  }

  @Test
  void dropItemToRoomPassesEffectIdThroughToInventoryService() {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    var dto =
        new net.firedevops.firemud.entitymanagement.dto.RoomGroundInventoryEntryDto(
            1L, "GI-1", "R-1", 99L, "Torch", "A small torch", 1, null, null, null);
    Mockito.when(
            inventoryService.dropItemToRoom(
                1L,
                7L,
                "GI-1",
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED,
                "R-1",
                99L,
                null,
                "",
                null,
                1,
                "effect-1",
                "41"))
        .thenReturn(dto);
    io.micrometer.core.instrument.MeterRegistry meterRegistry =
        Mockito.mock(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Counter counter =
        Mockito.mock(io.micrometer.core.instrument.Counter.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(counter);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityManagementGrpcService service =
        newService(
            pingService,
            characterService,
            equipmentService,
            inventoryService,
            roomEntityService,
            meterRegistry);

    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {}

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    verify(inventoryService)
        .dropItemToRoom(
            1L,
            7L,
            "GI-1",
            net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_SHARED,
            "R-1",
            99L,
            null,
            null,
            null,
            1,
            "effect-1",
            "41");
  }

  @Test
  void pickupItemFromRoomRejectsMalformedItemInstanceIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    PickupItemFromRoomResponse replayed =
        PickupItemFromRoomResponse.newBuilder()
            .setInventoryItem(
                net.firedevops.firemud.entitymanagement.v1.InventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-1"),
                Mockito.eq("PickupItemFromRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<PickupItemFromRoomResponse> ref = new AtomicReference<>();
    service.pickupItemFromRoom(
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setItemInstanceId("abc")
            .setQuantity(1)
            .setEffectId("effect-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PickupItemFromRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("itemInstanceId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void pickupItemFromRoomRejectsZeroQuantityBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    PickupItemFromRoomResponse replayed =
        PickupItemFromRoomResponse.newBuilder()
            .setInventoryItem(
                net.firedevops.firemud.entitymanagement.v1.InventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-qty-1"),
                Mockito.eq("PickupItemFromRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<PickupItemFromRoomResponse> ref = new AtomicReference<>();
    service.pickupItemFromRoom(
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(0)
            .setEffectId("effect-qty-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PickupItemFromRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("quantity must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void pickupItemFromRoomRejectsMalformedContainerInstanceIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    PickupItemFromRoomResponse replayed =
        PickupItemFromRoomResponse.newBuilder()
            .setInventoryItem(
                net.firedevops.firemud.entitymanagement.v1.InventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-container-1"),
                Mockito.eq("PickupItemFromRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<PickupItemFromRoomResponse> ref = new AtomicReference<>();
    service.pickupItemFromRoom(
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setContainerInstanceId("abc")
            .setQuantity(1)
            .setEffectId("effect-container-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PickupItemFromRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("containerInstanceId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void pickupItemFromRoomRejectsLegacyRuntimeRoomIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            meterRegistry);

    AtomicReference<PickupItemFromRoomResponse> ref = new AtomicReference<>();
    service.pickupItemFromRoom(
        PickupItemFromRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("room-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-room-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(PickupItemFromRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals(
        "roomInstanceId must be a runtime room id like R-1021", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService, replayService, attestationService);
  }

  @Test
  void dropItemToRoomRejectsMalformedItemInstanceIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    DropItemToRoomResponse replayed =
        DropItemToRoomResponse.newBuilder()
            .setRoomGroundItem(
                net.firedevops.firemud.entitymanagement.v1.RoomGroundInventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-1"),
                Mockito.eq("DropItemToRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<DropItemToRoomResponse> ref = new AtomicReference<>();
    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setItemInstanceId("abc")
            .setQuantity(1)
            .setEffectId("effect-1")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("itemInstanceId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void dropItemToRoomRejectsZeroQuantityBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    DropItemToRoomResponse replayed =
        DropItemToRoomResponse.newBuilder()
            .setRoomGroundItem(
                net.firedevops.firemud.entitymanagement.v1.RoomGroundInventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-qty-2"),
                Mockito.eq("DropItemToRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<DropItemToRoomResponse> ref = new AtomicReference<>();
    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setQuantity(0)
            .setEffectId("effect-qty-2")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("quantity must be positive", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void dropItemToRoomRejectsMalformedContainerInstanceIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    DropItemToRoomResponse replayed =
        DropItemToRoomResponse.newBuilder()
            .setRoomGroundItem(
                net.firedevops.firemud.entitymanagement.v1.RoomGroundInventoryItem.newBuilder()
                    .setItemId("99")
                    .setItemName("Replayed Torch")
                    .setQuantity(1))
            .build();
    Mockito.when(
            replayService.execute(
                Mockito.anyLong(),
                Mockito.eq("effect-container-2"),
                Mockito.eq("DropItemToRoom"),
                Mockito.anyString(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(replayed);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService(),
            meterRegistry);

    AtomicReference<DropItemToRoomResponse> ref = new AtomicReference<>();
    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("R-1")
            .setItemId("99")
            .setContainerInstanceId("abc")
            .setQuantity(1)
            .setEffectId("effect-container-2")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("containerInstanceId must be numeric", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService);
    verifyNoInteractions(replayService);
  }

  @Test
  void dropItemToRoomRejectsLegacyRuntimeRoomIdBeforeReplayLookup() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    CharacterService characterService = Mockito.mock(CharacterService.class);
    EquipmentService equipmentService = Mockito.mock(EquipmentService.class);
    InventoryService inventoryService = Mockito.mock(InventoryService.class);
    RoomEntityService roomEntityService = Mockito.mock(RoomEntityService.class);
    EntityMutationEffectReplayService replayService =
        Mockito.mock(EntityMutationEffectReplayService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    io.micrometer.core.instrument.MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    EntityManagementGrpcService service =
        new EntityManagementGrpcService(
            pingService,
            characterService,
            Mockito.mock(EntityDraftDesignDigestService.class),
            equipmentService,
            inventoryService,
            Mockito.mock(ContainerService.class),
            roomEntityService,
            replayService,
            Mockito.mock(EntityUpgradeValidationService.class),
            attestationService,
            meterRegistry);

    AtomicReference<DropItemToRoomResponse> ref = new AtomicReference<>();
    service.dropItemToRoom(
        DropItemToRoomRequest.newBuilder()
            .setTenantId("1")
            .setCharacterId("7")
            .setGameInstanceId("GI-1")
            .setPlayableStateScope(
                net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                    .PLAYABLE_STATE_SCOPE_SHARED)
            .setRoomInstanceId("room-1")
            .setItemId("99")
            .setQuantity(1)
            .setEffectId("effect-room-2")
            .setSessionAttestation("attestation")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(DropItemToRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals(
        "roomInstanceId must be a runtime room id like R-1021", ref.get().getError().getMessage());
    verifyNoInteractions(inventoryService, replayService, attestationService);
  }
}
