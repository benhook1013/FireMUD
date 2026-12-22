package net.firedevops.firemud.worldmanagement.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.security.GameplaySessionAttestationService;
import net.firedevops.firemud.common.security.PublicationReadGuard;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider.RetryableFixtureOwnerReadException;
import net.firedevops.firemud.worldmanagement.dto.InitialAdmissionBindHoldDto;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto;
import net.firedevops.firemud.worldmanagement.dto.RuntimeRoomDto;
import net.firedevops.firemud.worldmanagement.dto.WorldInstanceLifecycleSnapshotDto;
import net.firedevops.firemud.worldmanagement.service.InitialAdmissionBindHoldService;
import net.firedevops.firemud.worldmanagement.service.PingService;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.WorldDesignMutationService;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.service.WorldInstanceActivationService;
import net.firedevops.firemud.worldmanagement.service.WorldUpgradeValidationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;
import net.firedevops.firemud.worldmanagement.v1.AcquireInitialAdmissionBindHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.AcquireInitialAdmissionBindHoldResponse;
import net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.ApplyWorldDesignMutationRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyWorldDesignMutationResponse;
import net.firedevops.firemud.worldmanagement.v1.FailPreparedWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.FailPreparedWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestResponse;
import net.firedevops.firemud.worldmanagement.v1.GetRoomSnapshotRequest;
import net.firedevops.firemud.worldmanagement.v1.GetRoomSnapshotResponse;
import net.firedevops.firemud.worldmanagement.v1.PingRequest;
import net.firedevops.firemud.worldmanagement.v1.PingResponse;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.ValidateWorldUpgradeMappingsRequest;
import net.firedevops.firemud.worldmanagement.v1.ValidateWorldUpgradeMappingsResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class WorldManagementGrpcServiceTest {
  private static final String TEST_NAMESPACE = "test";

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
    return peer(TEST_NAMESPACE, service);
  }

  private static GrpcPeerIdentity peer(String namespace, String service) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static void runWithPeer(GrpcPeerIdentity peer, Runnable action) {
    Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).run(action);
  }

  private static PrepareWorldInstanceResponse invokePrepareWorldInstance(
      WorldManagementGrpcService service, PrepareWorldInstanceRequest request) {
    AtomicReference<PrepareWorldInstanceResponse> ref = new AtomicReference<>();
    service.prepareWorldInstance(request, responseObserver(ref));
    return ref.get();
  }

  private static ActivatePreparedWorldInstanceResponse invokeActivatePreparedWorldInstance(
      WorldManagementGrpcService service, ActivatePreparedWorldInstanceRequest request) {
    AtomicReference<ActivatePreparedWorldInstanceResponse> ref = new AtomicReference<>();
    service.activatePreparedWorldInstance(request, responseObserver(ref));
    return ref.get();
  }

  private static FailPreparedWorldInstanceResponse invokeFailPreparedWorldInstance(
      WorldManagementGrpcService service, FailPreparedWorldInstanceRequest request) {
    AtomicReference<FailPreparedWorldInstanceResponse> ref = new AtomicReference<>();
    service.failPreparedWorldInstance(request, responseObserver(ref));
    return ref.get();
  }

  private static TerminateWorldInstanceResponse invokeTerminateWorldInstance(
      WorldManagementGrpcService service, TerminateWorldInstanceRequest request) {
    AtomicReference<TerminateWorldInstanceResponse> ref = new AtomicReference<>();
    service.terminateWorldInstance(request, responseObserver(ref));
    return ref.get();
  }

  private static <T> StreamObserver<T> responseObserver(AtomicReference<T> ref) {
    return new StreamObserver<>() {
      @Override
      public void onNext(T value) {
        ref.set(value);
      }

      @Override
      public void onError(Throwable t) {
        throw new AssertionError("Lifecycle RPC failed", t);
      }

      @Override
      public void onCompleted() {}
    };
  }

  private static GetDraftDesignDigestResponse invokeDigest(
      WorldManagementGrpcService service, GetDraftDesignDigestRequest request) {
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    service.getDraftDesignDigest(
        request,
        new StreamObserver<>() {
          @Override
          public void onNext(GetDraftDesignDigestResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {
            error.set(t);
          }

          @Override
          public void onCompleted() {}
        });
    if (error.get() != null) {
      throw new AssertionError("Digest RPC failed", error.get());
    }
    return ref.get();
  }

  private static GetDraftDesignDigestResponse invokeDigestWithPeer(
      WorldManagementGrpcService service,
      GetDraftDesignDigestRequest request,
      GrpcPeerIdentity peer) {
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runWithPeer(peer, () -> ref.set(invokeDigest(service, request)));
    return ref.get();
  }

  private static ApplyWorldDesignMutationResponse invokeMutation(
      WorldManagementGrpcService service, ApplyWorldDesignMutationRequest request) {
    AtomicReference<ApplyWorldDesignMutationResponse> ref = new AtomicReference<>();
    service.applyWorldDesignMutation(
        request,
        new StreamObserver<>() {
          @Override
          public void onNext(ApplyWorldDesignMutationResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {
            throw new AssertionError("Draft mutation RPC failed", t);
          }

          @Override
          public void onCompleted() {}
        });
    return ref.get();
  }

  private static ApplyWorldDesignMutationRequest draftMutation(String tenantId) {
    return ApplyWorldDesignMutationRequest.newBuilder()
        .setTenantId(tenantId)
        .setVersionId("7")
        .setCommitId("commit-1")
        .setRevisionId("revision-1")
        .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
        .setAggregateType(WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
        .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
        .setScopeId("44")
        .setRegion(RegionDesignMutation.newBuilder().setName("North").build())
        .build();
  }

  private static void assertDraftMutationUnavailable(ApplyWorldDesignMutationResponse response) {
    assertNotNull(response);
    assertEquals("FAILED_PRECONDITION", response.getError().getCode());
    assertEquals(
        "Complete Draft caller/tenant authorization and owner publication proof are unavailable.",
        response.getError().getMessage());
    assertEquals(1, response.getAllFields().size());
    assertTrue(
        response
            .getAllFields()
            .containsKey(
                ApplyWorldDesignMutationResponse.getDescriptor().findFieldByName("error")));
  }

  private static AcquireInitialAdmissionBindHoldResponse invokeInitialBindAcquire(
      WorldManagementGrpcService service, AcquireInitialAdmissionBindHoldRequest request) {
    AtomicReference<AcquireInitialAdmissionBindHoldResponse> ref = new AtomicReference<>();
    service.acquireInitialAdmissionBindHold(
        request,
        new StreamObserver<>() {
          @Override
          public void onNext(AcquireInitialAdmissionBindHoldResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {
            throw new AssertionError("Initial bind hold RPC failed", t);
          }

          @Override
          public void onCompleted() {}
        });
    return ref.get();
  }

  private static AcquireInitialAdmissionBindHoldRequest initialBindAcquireRequest() {
    return AcquireInitialAdmissionBindHoldRequest.newBuilder()
        .setTenantId("42")
        .setGameInstanceId("101")
        .setVersionId("11")
        .setExpectedActiveLifecycleEpoch(7L)
        .setInitialAdmissionRequestId("initial-admission-1")
        .setRequestDigest("a".repeat(64))
        .setRealmUuid("00000000-0000-0000-0000-000000000001")
        .setPlayableStateNamespaceUuid("00000000-0000-0000-0000-000000000002")
        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
        .setExpectedNoPriorPointer(true)
        .setExpectedCatalogRevision(1L)
        .build();
  }

  @Nested
  class InitialAdmissionBindHoldBoundaryTest {
    @Test
    void initialAdmissionHoldAcquireDeniesMissingOrWrongWorkloadProof() {
      InitialAdmissionBindHoldService holdService =
          Mockito.mock(InitialAdmissionBindHoldService.class);
      WorldManagementGrpcService service =
          newService(
              Mockito.mock(PingService.class),
              Mockito.mock(RoomService.class),
              new SimpleMeterRegistry());
      service.configureInitialAdmissionBindHoldBoundary(holdService, TEST_NAMESPACE);
      SessionContext.clear();

      var noPeerResponse = invokeInitialBindAcquire(service, initialBindAcquireRequest());
      assertEquals("PERMISSION_DENIED", noPeerResponse.getError().getCode());

      AtomicReference<AcquireInitialAdmissionBindHoldResponse> wrongPeerResponse =
          new AtomicReference<>();
      runWithPeer(
          peer("entity-management-service"),
          () ->
              wrongPeerResponse.set(
                  invokeInitialBindAcquire(service, initialBindAcquireRequest())));
      assertEquals("PERMISSION_DENIED", wrongPeerResponse.get().getError().getCode());

      AtomicReference<AcquireInitialAdmissionBindHoldResponse> wrongNamespaceResponse =
          new AtomicReference<>();
      runWithPeer(
          new GrpcPeerIdentity(
              "spiffe://firemud/ns/other/sa/game-session-service", "other", "game-session-service"),
          () ->
              wrongNamespaceResponse.set(
                  invokeInitialBindAcquire(service, initialBindAcquireRequest())));
      assertEquals("PERMISSION_DENIED", wrongNamespaceResponse.get().getError().getCode());
      Mockito.verifyNoInteractions(holdService);
    }

    @Test
    void initialAdmissionHoldAcquireAcceptsOnlyGameSessionPeerAndReturnsExactFenceTuple() {
      InitialAdmissionBindHoldService holdService =
          Mockito.mock(InitialAdmissionBindHoldService.class);
      Mockito.when(holdService.acquire(Mockito.any()))
          .thenReturn(
              new InitialAdmissionBindHoldDto(
                  "00000000-0000-0000-0000-000000000003",
                  "00000000-0000-0000-0000-000000000004",
                  42L,
                  "00000000-0000-0000-0000-000000000001",
                  "00000000-0000-0000-0000-000000000002",
                  "SHARED",
                  101L,
                  11L,
                  7L,
                  "initial-admission-1",
                  "a".repeat(64),
                  true,
                  1L,
                  "PENDING",
                  java.time.Instant.parse("2026-10-01T00:05:00Z")));
      WorldManagementGrpcService service =
          newService(
              Mockito.mock(PingService.class),
              Mockito.mock(RoomService.class),
              new SimpleMeterRegistry());
      service.configureInitialAdmissionBindHoldBoundary(holdService, TEST_NAMESPACE);
      SessionContext.clear();
      AtomicReference<AcquireInitialAdmissionBindHoldResponse> response = new AtomicReference<>();

      runWithPeer(
          peer("game-session-service"),
          () -> response.set(invokeInitialBindAcquire(service, initialBindAcquireRequest())));

      assertEquals("", response.get().getError().getCode());
      assertEquals("00000000-0000-0000-0000-000000000003", response.get().getHold().getHoldId());
      assertEquals("00000000-0000-0000-0000-000000000004", response.get().getHold().getHoldFence());
      assertEquals(1L, response.get().getHold().getExpectedCatalogRevision());
      assertEquals(
          PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
          response.get().getHold().getPlayableStateScope());
      Mockito.verify(holdService)
          .acquire(
              new net.firedevops.firemud.worldmanagement.dto.InitialAdmissionBindHoldRequest(
                  42L,
                  101L,
                  11L,
                  7L,
                  "initial-admission-1",
                  "a".repeat(64),
                  "00000000-0000-0000-0000-000000000001",
                  "00000000-0000-0000-0000-000000000002",
                  "SHARED",
                  true,
                  1L));
    }

    @Test
    void initialAdmissionHoldAcquireRejectsUnspecifiedAndUnrecognizedScopes() {
      InitialAdmissionBindHoldService holdService =
          Mockito.mock(InitialAdmissionBindHoldService.class);
      WorldManagementGrpcService service =
          newService(
              Mockito.mock(PingService.class),
              Mockito.mock(RoomService.class),
              new SimpleMeterRegistry());
      service.configureInitialAdmissionBindHoldBoundary(holdService, TEST_NAMESPACE);
      SessionContext.clear();

      AtomicReference<AcquireInitialAdmissionBindHoldResponse> unspecifiedResponse =
          new AtomicReference<>();
      runWithPeer(
          peer("game-session-service"),
          () ->
              unspecifiedResponse.set(
                  invokeInitialBindAcquire(
                      service,
                      initialBindAcquireRequest().toBuilder()
                          .setPlayableStateScope(
                              PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED)
                          .build())));
      assertEquals("INVALID_ARGUMENT", unspecifiedResponse.get().getError().getCode());

      AtomicReference<AcquireInitialAdmissionBindHoldResponse> unrecognizedResponse =
          new AtomicReference<>();
      runWithPeer(
          peer("game-session-service"),
          () ->
              unrecognizedResponse.set(
                  invokeInitialBindAcquire(
                      service,
                      initialBindAcquireRequest().toBuilder()
                          .setPlayableStateScopeValue(999)
                          .build())));
      assertEquals("INVALID_ARGUMENT", unrecognizedResponse.get().getError().getCode());
      Mockito.verifyNoInteractions(holdService);
    }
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

  private WorldManagementGrpcService newService(
      PingService pingService, RoomService roomService, MeterRegistry meterRegistry) {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    return new WorldManagementGrpcService(
        pingService,
        roomService,
        activationService,
        digestService,
        Mockito.mock(WorldDesignMutationService.class),
        Mockito.mock(WorldUpgradeValidationService.class),
        attestationService,
        meterRegistry,
        new ObjectMapper(),
        (PublicationReadGuard) null);
  }

  private WorldManagementGrpcService newServiceWithoutContext(
      PingService pingService, RoomService roomService, MeterRegistry meterRegistry) {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    return new WorldManagementGrpcService(
        pingService,
        roomService,
        activationService,
        digestService,
        Mockito.mock(WorldDesignMutationService.class),
        Mockito.mock(WorldUpgradeValidationService.class),
        attestationService,
        meterRegistry,
        new ObjectMapper(),
        (PublicationReadGuard) null);
  }

  @Test
  void getDraftDesignDigestReturnsVersionScopedDigest() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    Mockito.when(digestService.getDraftDesignDigest("1", "7"))
        .thenReturn(
            new WorldDraftDesignDigestService.WorldDraftDesignDigest(
                "1", "7", "version:7", "digest-world", 1));
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());

    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runAsGameDesign(() -> ref.set(invokeDigest(service, fullDigestRequest("1", "7"))));

    assertEquals("7", ref.get().getVersionId());
    assertEquals("version:7", ref.get().getAppliedCommitId());
  }

  @Test
  void getDraftDesignDigestRejectsForgedInternalSessionClaimWithoutPeerIdentity() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    GetDraftDesignDigestResponse response = invokeDigest(service, fullDigestRequest("1", "7"));
    assertEquals("PERMISSION_DENIED", response.getError().getCode());
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestFailsClosedWhenWorkloadNamespaceIsMissingOrInvalid() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    for (String workloadNamespace : new String[] {null, " ", "not a namespace"}) {
      WorldManagementGrpcService service =
          new WorldManagementGrpcService(
              Mockito.mock(PingService.class),
              Mockito.mock(RoomService.class),
              Mockito.mock(WorldInstanceActivationService.class),
              digestService,
              Mockito.mock(WorldDesignMutationService.class),
              Mockito.mock(WorldUpgradeValidationService.class),
              Mockito.mock(GameplaySessionAttestationService.class),
              new SimpleMeterRegistry(),
              new ObjectMapper(),
              workloadNamespace);

      assertEquals(
          "PERMISSION_DENIED",
          invokeDigestWithPeer(service, fullDigestRequest("1", "7"), peer("game-design-service"))
              .getError()
              .getCode(),
          "workload namespace: " + workloadNamespace);
      Mockito.verifyNoInteractions(digestService);
    }
  }

  @Test
  void getDraftDesignDigestRejectsWrongPeerBeforeReadingDigest() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "forged-but-not-authoritative", "instance-1");

    GetDraftDesignDigestResponse response =
        invokeDigestWithPeer(
            service, fullDigestRequest("1", "7"), peer("entity-management-service"));

    assertEquals("PERMISSION_DENIED", response.getError().getCode());
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsUserOrAdminJwtBeforeReadingDigest() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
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
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsChangedBindingBeforeOwnerRead() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runAsGameDesign(() ->
        ref.set(
            invokeDigest(
                service,
                fullDigestRequest("1", "7").toBuilder().setRequestDigest("0".repeat(64)).build())));
    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsScriptPatchScope() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("1", "7", "patch-1", "request-7");
    GetDraftDesignDigestRequest request =
        GetDraftDesignDigestRequest.newBuilder()
            .setTenantId(binding.tenantId())
            .setBaseVersionId(binding.baseVersionId())
            .setScriptPatchVersion(binding.scriptPatchVersion())
            .setPublishRequestId(binding.publishRequestId())
            .setDerivedWorkflowIdentity(binding.derivedWorkflowIdentity())
            .setRequestDigest(binding.requestDigest())
            .build();
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runAsGameDesign(() -> ref.set(invokeDigest(service, request)));
    assertEquals("UNSUPPORTED_SCOPE", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(digestService);
  }

  @Test
  void getDraftDesignDigestRejectsOwnerTenantMismatch() {
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    Mockito.when(digestService.getDraftDesignDigest("1", "7"))
        .thenReturn(
            new WorldDraftDesignDigestService.WorldDraftDesignDigest(
                "other-tenant", "7", "version:7", "digest-world", 1));
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            publicationReadGuard());
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-design-service", "test-instance");
    AtomicReference<GetDraftDesignDigestResponse> ref = new AtomicReference<>();
    runAsGameDesign(() -> ref.set(invokeDigest(service, fullDigestRequest("1", "7"))));
    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verify(digestService).getDraftDesignDigest("1", "7");
  }

  @Test
  void applyWorldDesignMutationFailsClosedBeforeOwnerReadsOrMutation() {
    WorldDesignMutationService mutationService = Mockito.mock(WorldDesignMutationService.class);
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            mutationService,
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            new SimpleMeterRegistry(),
            new ObjectMapper(),
            (PublicationReadGuard) null);

    SessionContext.clear();
    assertDraftMutationUnavailable(invokeMutation(service, draftMutation("42")));

    AtomicReference<ApplyWorldDesignMutationResponse> gameDesignResponse = new AtomicReference<>();
    runWithPeer(
        peer("game-design-service"),
        () -> gameDesignResponse.set(invokeMutation(service, draftMutation("42"))));
    assertDraftMutationUnavailable(gameDesignResponse.get());

    AtomicReference<ApplyWorldDesignMutationResponse> otherWorkloadResponse =
        new AtomicReference<>();
    runWithPeer(
        peer("account-service"),
        () -> otherWorkloadResponse.set(invokeMutation(service, draftMutation("42"))));
    assertDraftMutationUnavailable(otherWorkloadResponse.get());

    AtomicReference<ApplyWorldDesignMutationResponse> crossTenantResponse = new AtomicReference<>();
    runWithPeer(
        peer("game-design-service"),
        () -> crossTenantResponse.set(invokeMutation(service, draftMutation("84"))));
    assertDraftMutationUnavailable(crossTenantResponse.get());

    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    AtomicReference<ApplyWorldDesignMutationResponse> gameSessionResponse = new AtomicReference<>();
    runWithPeer(
        peer("game-session-service"),
        () -> gameSessionResponse.set(invokeMutation(service, draftMutation("42"))));
    assertDraftMutationUnavailable(gameSessionResponse.get());

    Mockito.verifyNoInteractions(mutationService);
    SessionContext.clear();
  }

  @Test
  void prepareWorldInstanceReturnsLifecycleSnapshot() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.clear();
    Mockito.when(
            activationService.prepareWorldInstance(
                Mockito.argThat(
                    request -> request.tenantId() == 1L && request.gameInstanceId() == 55L)))
        .thenReturn(
            new WorldInstanceLifecycleSnapshotDto(
                1L,
                55L,
                7L,
                "cp-1",
                "ld-1",
                11L,
                77L,
                "genrev-11",
                "prb:1:11:77",
                4L,
                1L,
                "PREPARING"));
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            activationService,
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());

    AtomicReference<PrepareWorldInstanceResponse> ref = new AtomicReference<>();
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.prepareWorldInstance(
                PrepareWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("55")
                    .setGameTemplateId("7")
                    .setControlPlaneRequestId("cp-1")
                    .setLaunchDescriptorId("ld-1")
                    .setVersionId("11")
                    .setRuntimeFlagsJson("{}")
                    .setGenerationConfigRevision("genrev-11")
                    .setReleaseBundleId("77")
                    .setPublishedReleaseBundleRef("prb:1:11:77")
                    .setVersionStateEpoch(4L)
                    .build(),
                responseObserver(ref)));

    assertEquals("55", ref.get().getWorldInstance().getGameInstanceId());
    assertEquals(1L, ref.get().getWorldInstance().getLifecycleEpoch());
  }

  @Test
  void fixtureInstallationDependencyFailuresUseTransportUnavailable() {
    SessionContext.clear();
    var activation = Mockito.mock(WorldInstanceActivationService.class);
    var meterRegistry = new SimpleMeterRegistry();
    var service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            activation,
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());
    Mockito.when(activation.prepareWorldInstance(Mockito.any()))
        .thenThrow(new RegistryUnavailableException("unavailable fixture owner"));
    Mockito.when(activation.activatePreparedWorldInstance(1L, 55L, 1L))
        .thenThrow(new WorldLifecycleCommandServiceImpl.FixtureStorageUnavailableException());

    var prepare = unavailableObserver(PrepareWorldInstanceResponse.class);
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.prepareWorldInstance(
                PrepareWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("55")
                    .setGameTemplateId("7")
                    .setControlPlaneRequestId("cp-1")
                    .setLaunchDescriptorId("ld-1")
                    .setVersionId("11")
                    .setRuntimeFlagsJson("{}")
                    .setGenerationConfigRevision("genrev-11")
                    .setReleaseBundleId("77")
                    .setPublishedReleaseBundleRef("prb:1:11:77")
                    .setVersionStateEpoch(4L)
                    .build(),
                prepare));
    assertOnlyTransportUnavailable(prepare);
    assertFixtureTransportCounts(meterRegistry, 1, 0);

    var activate = unavailableObserver(ActivatePreparedWorldInstanceResponse.class);
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.activatePreparedWorldInstance(
                ActivatePreparedWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("55")
                    .setExpectedLifecycleEpoch(1L)
                    .build(),
                activate));
    assertOnlyTransportUnavailable(activate);
    assertFixtureTransportCounts(meterRegistry, 2, 0);
  }

  @Test
  void fixtureOwnerReadDependencyFailuresPreserveTransportStatus() {
    SessionContext.clear();
    var activation = Mockito.mock(WorldInstanceActivationService.class);
    var meterRegistry = new SimpleMeterRegistry();
    var service =
        new WorldManagementGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RoomService.class),
            activation,
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());
    var unavailable = Mockito.mock(RetryableFixtureOwnerReadException.class);
    var deadline = Mockito.mock(RetryableFixtureOwnerReadException.class);
    Mockito.when(unavailable.code()).thenReturn(io.grpc.Status.Code.UNAVAILABLE);
    Mockito.when(deadline.code()).thenReturn(io.grpc.Status.Code.DEADLINE_EXCEEDED);
    Mockito.when(activation.prepareWorldInstance(Mockito.any())).thenThrow(unavailable);
    Mockito.when(activation.activatePreparedWorldInstance(1L, 55L, 1L)).thenThrow(deadline);

    var prepare = unavailableObserver(PrepareWorldInstanceResponse.class);
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.prepareWorldInstance(
                PrepareWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("55")
                    .setGameTemplateId("7")
                    .setControlPlaneRequestId("cp-1")
                    .setLaunchDescriptorId("ld-1")
                    .setVersionId("11")
                    .setRuntimeFlagsJson("{}")
                    .setGenerationConfigRevision("genrev-11")
                    .setReleaseBundleId("77")
                    .setPublishedReleaseBundleRef("prb:1:11:77")
                    .setVersionStateEpoch(4L)
                    .build(),
                prepare));
    assertOnlyTransportUnavailable(prepare);
    assertFixtureTransportCounts(meterRegistry, 1, 0);

    var activate = unavailableObserver(ActivatePreparedWorldInstanceResponse.class);
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.activatePreparedWorldInstance(
                ActivatePreparedWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("55")
                    .setExpectedLifecycleEpoch(1L)
                    .build(),
                activate));
    var error = org.mockito.ArgumentCaptor.forClass(Throwable.class);
    Mockito.verify(activate).onError(error.capture());
    var status = io.grpc.Status.fromThrowable(error.getValue());
    assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, status.getCode());
    assertEquals("World fixture owner read temporarily unavailable", status.getDescription());
    Mockito.verifyNoMoreInteractions(activate);
    assertFixtureTransportCounts(meterRegistry, 1, 1);
  }

  private static void assertFixtureTransportCounts(
      MeterRegistry meterRegistry, int unavailable, int deadline) {
    assertEquals(
        unavailable,
        meterRegistry.get("grpc.app_error").tag("code", "UNAVAILABLE").counter().count());
    if (deadline > 0) {
      assertEquals(
          deadline,
          meterRegistry.get("grpc.app_error").tag("code", "DEADLINE_EXCEEDED").counter().count());
    }
    assertEquals(deadline > 0 ? 2 : 1, meterRegistry.find("grpc.app_error").counters().size());
  }

  @SuppressWarnings("unchecked")
  private static <T> StreamObserver<T> unavailableObserver(Class<T> responseType) {
    return (StreamObserver<T>) Mockito.mock(StreamObserver.class);
  }

  private static void assertOnlyTransportUnavailable(StreamObserver<?> observer) {
    var error = org.mockito.ArgumentCaptor.forClass(Throwable.class);
    Mockito.verify(observer).onError(error.capture());
    assertEquals(
        io.grpc.Status.Code.UNAVAILABLE, io.grpc.Status.fromThrowable(error.getValue()).getCode());
    Mockito.verifyNoMoreInteractions(observer);
  }

  @Test
  void prepareWorldInstanceRejectsZeroTenantId() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.clear();
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            activationService,
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());

    AtomicReference<PrepareWorldInstanceResponse> ref = new AtomicReference<>();
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.prepareWorldInstance(
                PrepareWorldInstanceRequest.newBuilder()
                    .setTenantId("0")
                    .setGameInstanceId("55")
                    .setGameTemplateId("7")
                    .setControlPlaneRequestId("cp-1")
                    .setLaunchDescriptorId("ld-1")
                    .setVersionId("11")
                    .setRuntimeFlagsJson("{}")
                    .setGenerationConfigRevision("genrev-11")
                    .setReleaseBundleId("77")
                    .setPublishedReleaseBundleRef("prb:1:11:77")
                    .setVersionStateEpoch(4L)
                    .build(),
                responseObserver(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be positive", ref.get().getError().getMessage());
    Mockito.verifyNoInteractions(activationService);
  }

  @Test
  void activatePreparedWorldInstanceRejectsMalformedGameInstanceId() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.clear();
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            activationService,
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            publicationReadGuard());

    AtomicReference<ActivatePreparedWorldInstanceResponse> ref = new AtomicReference<>();
    runWithPeer(
        peer("game-session-service"),
        () ->
            service.activatePreparedWorldInstance(
                ActivatePreparedWorldInstanceRequest.newBuilder()
                    .setTenantId("1")
                    .setGameInstanceId("abc")
                    .setExpectedLifecycleEpoch(3L)
                    .build(),
                responseObserver(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("gameInstanceId must be numeric", ref.get().getError().getMessage());
    Mockito.verifyNoInteractions(activationService);
  }

  @Test
  void lifecycleMutationsRequireSameNamespaceGameSessionPeerBeforeParsingOrOwnerCalls() {
    SessionContext.clear();
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    WorldManagementGrpcService configuredService =
        lifecycleService(activationService, publicationReadGuard());

    assertLifecycleEndpointsDenied(configuredService, null);
    assertLifecycleEndpointsDenied(configuredService, peer("account-service"));
    assertLifecycleEndpointsDenied(configuredService, peer("other-test", "game-session-service"));

    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    assertLifecycleEndpointsDenied(configuredService, peer("game-session-service"));
    SessionContext.clear();

    SessionContext.setContext(null, List.of("tenantAdmin"), Map.of());
    assertLifecycleEndpointsDenied(configuredService, peer("game-session-service"));
    SessionContext.clear();

    WorldManagementGrpcService missingNamespaceService = lifecycleService(activationService, null);
    assertLifecycleEndpointsDenied(missingNamespaceService, peer("game-session-service"));

    Mockito.verifyNoInteractions(activationService);
    SessionContext.clear();
  }

  @Test
  void authorizedGameSessionPeerReachesAllLifecycleOwners() {
    SessionContext.setContext(
        null, List.of(), Map.of(), true, "game-session-service", "test-instance");
    WorldInstanceActivationService activationService =
        Mockito.mock(WorldInstanceActivationService.class);
    WorldInstanceLifecycleSnapshotDto snapshot =
        new WorldInstanceLifecycleSnapshotDto(
            1L, 55L, 7L, "cp-1", "ld-1", 11L, 77L, "genrev-11", "prb:1:11:77", 4L, 2L, "ACTIVE");
    Mockito.when(activationService.activatePreparedWorldInstance(1L, 55L, 2L)).thenReturn(snapshot);
    Mockito.when(activationService.failPreparedWorldInstance(1L, 55L, 2L, "reason"))
        .thenReturn(snapshot);
    Mockito.when(activationService.terminateWorldInstance(1L, 55L, 2L, "termination-1", "reason"))
        .thenReturn(snapshot);
    WorldManagementGrpcService service =
        lifecycleService(activationService, publicationReadGuard());

    AtomicReference<ActivatePreparedWorldInstanceResponse> activateResponse =
        new AtomicReference<>();
    AtomicReference<FailPreparedWorldInstanceResponse> failResponse = new AtomicReference<>();
    AtomicReference<TerminateWorldInstanceResponse> terminateResponse = new AtomicReference<>();
    runWithPeer(
        peer("game-session-service"),
        () -> {
          service.activatePreparedWorldInstance(
              ActivatePreparedWorldInstanceRequest.newBuilder()
                  .setTenantId("1")
                  .setGameInstanceId("55")
                  .setExpectedLifecycleEpoch(2L)
                  .build(),
              responseObserver(activateResponse));
          service.failPreparedWorldInstance(
              FailPreparedWorldInstanceRequest.newBuilder()
                  .setTenantId("1")
                  .setGameInstanceId("55")
                  .setExpectedLifecycleEpoch(2L)
                  .setReason("reason")
                  .build(),
              responseObserver(failResponse));
          service.terminateWorldInstance(
              TerminateWorldInstanceRequest.newBuilder()
                  .setTenantId("1")
                  .setGameInstanceId("55")
                  .setExpectedLifecycleEpoch(2L)
                  .setTerminationRequestId("termination-1")
                  .setReason("reason")
                  .build(),
              responseObserver(terminateResponse));
        });

    assertEquals(
        WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE,
        activateResponse.get().getWorldInstance().getStatus());
    assertEquals(
        WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE,
        failResponse.get().getWorldInstance().getStatus());
    assertEquals(
        WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE,
        terminateResponse.get().getWorldInstance().getStatus());
    Mockito.verify(activationService).activatePreparedWorldInstance(1L, 55L, 2L);
    Mockito.verify(activationService).failPreparedWorldInstance(1L, 55L, 2L, "reason");
    Mockito.verify(activationService)
        .terminateWorldInstance(1L, 55L, 2L, "termination-1", "reason");
    SessionContext.clear();
  }

  private static WorldManagementGrpcService lifecycleService(
      WorldInstanceActivationService activationService, PublicationReadGuard readGuard) {
    return new WorldManagementGrpcService(
        Mockito.mock(PingService.class),
        Mockito.mock(RoomService.class),
        activationService,
        Mockito.mock(WorldDraftDesignDigestService.class),
        Mockito.mock(WorldDesignMutationService.class),
        Mockito.mock(WorldUpgradeValidationService.class),
        Mockito.mock(GameplaySessionAttestationService.class),
        new SimpleMeterRegistry(),
        new ObjectMapper(),
        readGuard);
  }

  private static void assertLifecycleEndpointsDenied(
      WorldManagementGrpcService service, GrpcPeerIdentity caller) {
    Runnable assertDenied =
        () -> {
          var prepare =
              invokePrepareWorldInstance(service, PrepareWorldInstanceRequest.getDefaultInstance());
          var activate =
              invokeActivatePreparedWorldInstance(
                  service, ActivatePreparedWorldInstanceRequest.getDefaultInstance());
          var fail =
              invokeFailPreparedWorldInstance(
                  service, FailPreparedWorldInstanceRequest.getDefaultInstance());
          var terminate =
              invokeTerminateWorldInstance(
                  service, TerminateWorldInstanceRequest.getDefaultInstance());

          assertEquals("PERMISSION_DENIED", prepare.getError().getCode());
          assertFalse(prepare.hasWorldInstance());
          assertEquals("PERMISSION_DENIED", activate.getError().getCode());
          assertFalse(activate.hasWorldInstance());
          assertEquals("PERMISSION_DENIED", fail.getError().getCode());
          assertFalse(fail.hasWorldInstance());
          assertEquals("PERMISSION_DENIED", terminate.getError().getCode());
          assertFalse(terminate.hasWorldInstance());
        };
    if (caller == null) {
      assertDenied.run();
    } else {
      runWithPeer(caller, assertDenied);
    }
  }

  @Test
  void validateWorldUpgradeMappingsReturnsCompatibilityPayload() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    WorldUpgradeValidationService validationService =
        Mockito.mock(WorldUpgradeValidationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    Mockito.when(validationService.validateWorldUpgradeMappings(1L, 55L, 11L, "remap-1"))
        .thenReturn(
            new net.firedevops.firemud.worldmanagement.dto.WorldUpgradeValidationResultDto(
                List.of("S3"),
                List.of("world_instance", "room_instance"),
                false,
                "COMPATIBLE",
                false,
                List.of(),
                "remap-1"));
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            validationService,
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<ValidateWorldUpgradeMappingsResponse> ref = new AtomicReference<>();
    service.validateWorldUpgradeMappings(
        ValidateWorldUpgradeMappingsRequest.newBuilder()
            .setTenantId("1")
            .setSourceGameInstanceId("55")
            .setTargetVersionId("11")
            .setRemapSetId("remap-1")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ValidateWorldUpgradeMappingsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals(
        net.firedevops.firemud.worldmanagement.v1.UpgradeValidationResult
            .UPGRADE_VALIDATION_RESULT_COMPATIBLE,
        ref.get().getResult());
    assertEquals("remap-1", ref.get().getRemapSetId());
    assertEquals(2, ref.get().getCheckedFamiliesCount());
  }

  @Test
  void validateWorldUpgradeMappingsRejectsZeroTargetVersionId() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldUpgradeValidationService validationService =
        Mockito.mock(WorldUpgradeValidationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            validationService,
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<ValidateWorldUpgradeMappingsResponse> ref = new AtomicReference<>();
    service.validateWorldUpgradeMappings(
        ValidateWorldUpgradeMappingsRequest.newBuilder()
            .setTenantId("1")
            .setSourceGameInstanceId("55")
            .setTargetVersionId("0")
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ValidateWorldUpgradeMappingsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("targetVersionId must be positive", ref.get().getError().getMessage());
    Mockito.verifyNoInteractions(validationService);
  }

  @Test
  void pingReturnsPong() {
    PingService pingService = Mockito.mock(PingService.class);
    Mockito.when(pingService.ping()).thenReturn("pong");
    RoomService roomService = Mockito.mock(RoomService.class);
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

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
  void getRoomInvalidIdReturnsErrorDetail() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

    AtomicReference<net.firedevops.firemud.worldmanagement.v1.GetRoomResponse> ref =
        new AtomicReference<>();
    service.getRoom(
        net.firedevops.firemud.worldmanagement.v1.GetRoomRequest.newBuilder()
            .setTenantId("bad")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(net.firedevops.firemud.worldmanagement.v1.GetRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must be numeric", ref.get().getError().getMessage());
  }

  @Test
  void getRoomReturnsTypedRuntimeRoomPayload() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    Mockito.when(roomService.getRoom(1L, 41L, 1L))
        .thenReturn(new RuntimeRoomDto(1L, 1L, 41L, 7L, "Room A", "Seed room A"));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

    AtomicReference<net.firedevops.firemud.worldmanagement.v1.GetRoomResponse> ref =
        new AtomicReference<>();
    service.getRoom(
        net.firedevops.firemud.worldmanagement.v1.GetRoomRequest.newBuilder()
            .setTenantId("1")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(net.firedevops.firemud.worldmanagement.v1.GetRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("1", ref.get().getRoom().getTenantId());
    assertEquals("41", ref.get().getRoom().getGameInstanceId());
    assertEquals("R-1", ref.get().getRoom().getRoomInstanceId());
    assertEquals("7", ref.get().getRoom().getRegionId());
    assertEquals("Room A", ref.get().getRoom().getName());
    assertEquals("Seed room A", ref.get().getRoom().getDescription());
  }

  @Test
  void getRoomSnapshotMissingGameInstanceIdReturnsInvalidArgument() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

    AtomicReference<GetRoomSnapshotResponse> ref = new AtomicReference<>();
    service.getRoomSnapshot(
        GetRoomSnapshotRequest.newBuilder().setTenantId("1").setPreferredLocale("fr").build(),
        new StreamObserver<>() {
          @Override
          public void onNext(GetRoomSnapshotResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("gameInstanceId must be specified", ref.get().getError().getMessage());
  }

  @Test
  void getRoomRejectsMismatchedTenantIdsBeforeAttestationAndLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            attestationService,
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<net.firedevops.firemud.worldmanagement.v1.GetRoomResponse> ref =
        new AtomicReference<>();
    service.getRoom(
        net.firedevops.firemud.worldmanagement.v1.GetRoomRequest.newBuilder()
            .setTenantId("1")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setTenantId("2")
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(net.firedevops.firemud.worldmanagement.v1.GetRoomResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("tenantId must match roomInstance.tenantId", ref.get().getError().getMessage());
    Mockito.verifyNoInteractions(roomService, attestationService);
  }

  @Test
  void getRoomSnapshotRejectsBlankGameInstanceIdBeforeAttestationAndLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            attestationService,
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<GetRoomSnapshotResponse> ref = new AtomicReference<>();
    service.getRoomSnapshot(
        GetRoomSnapshotRequest.newBuilder()
            .setTenantId("1")
            .setPreferredLocale("fr")
            .setSessionAttestation("probe")
            .setRoomInstance(RoomInstanceRef.newBuilder().setRoomInstanceId("R-1").build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(GetRoomSnapshotResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    assertEquals("gameInstanceId must be specified", ref.get().getError().getMessage());
    Mockito.verifyNoInteractions(roomService, attestationService);
  }

  @Test
  void getRoomSnapshotMissingRoomReturnsNotFound() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    Mockito.when(roomService.getRoomSnapshot(1L, 41L, 1L, "fr"))
        .thenThrow(new IllegalArgumentException("Room not found"));
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

    AtomicReference<GetRoomSnapshotResponse> ref = new AtomicReference<>();
    service.getRoomSnapshot(
        GetRoomSnapshotRequest.newBuilder()
            .setTenantId("1")
            .setPreferredLocale("fr")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(GetRoomSnapshotResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertEquals("NOT_FOUND", ref.get().getError().getCode());
  }

  @Test
  void getRoomSnapshotReturnsSnapshot() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    Mockito.when(roomService.getRoomSnapshot(1L, 41L, 1L, "fr"))
        .thenReturn(
            new RoomSnapshotDto(
                1L,
                1L,
                41L,
                "Room A",
                "Seed room A",
                "Seed room A",
                List.of(
                    new RoomSnapshotDto.RoomExitSnapshotDto(
                        1L, 2L, "Room B", "NORTH", "NORTH", "Leads toward Room B", 1)),
                Map.of("weather", "dim"),
                List.of()));
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service = newService(pingService, roomService, meterRegistry);

    AtomicReference<GetRoomSnapshotResponse> ref = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    service.getRoomSnapshot(
        GetRoomSnapshotRequest.newBuilder()
            .setTenantId("1")
            .setPreferredLocale("fr")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(GetRoomSnapshotResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {
            error.set(t);
          }

          @Override
          public void onCompleted() {}
        });

    assertEquals(null, error.get());
    assertNotNull(ref.get());
    assertEquals("Room A", ref.get().getSnapshot().getRoomName());
    assertEquals("R-1", ref.get().getSnapshot().getRoomInstanceId());
    assertEquals("R-2", ref.get().getSnapshot().getExits(0).getTargetRoomInstanceId());
    assertEquals("1:41:R-1", ref.get().getSnapshot().getWorldSnapshotId());
    assertEquals("NORTH", ref.get().getSnapshot().getExits(0).getDirection());
    assertEquals("dim", ref.get().getSnapshot().getAmbientState().getWeather());
  }

  @Test
  void getRoomSnapshotAllowsInternalServiceReadPath() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    Mockito.when(roomService.getRoomSnapshot(1L, 41L, 1L, "fr"))
        .thenReturn(
            new RoomSnapshotDto(
                1L,
                1L,
                41L,
                "Room A",
                "Seed room A",
                "Seed room A",
                List.of(),
                Map.of(),
                List.of()));
    MeterRegistry meterRegistry = Mockito.mock(MeterRegistry.class);
    Mockito.when(meterRegistry.counter(Mockito.anyString(), Mockito.any(String[].class)))
        .thenReturn(Mockito.mock(io.micrometer.core.instrument.Counter.class));
    WorldManagementGrpcService service =
        newServiceWithoutContext(pingService, roomService, meterRegistry);

    AtomicReference<GetRoomSnapshotResponse> ref = new AtomicReference<>();
    service.getRoomSnapshot(
        GetRoomSnapshotRequest.newBuilder()
            .setTenantId("1")
            .setPreferredLocale("fr")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(GetRoomSnapshotResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertNotNull(ref.get());
    assertEquals(false, ref.get().hasError());
    assertEquals("Room A", ref.get().getSnapshot().getRoomName());
  }

  @Test
  void getRoomRejectsMalformedRuntimeRoomInstanceIdBeforeAttestationAndLookup() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    GameplaySessionAttestationService attestationService =
        Mockito.mock(GameplaySessionAttestationService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            attestationService,
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<net.firedevops.firemud.worldmanagement.v1.GetRoomResponse> ref =
        new AtomicReference<>();
    service.getRoom(
        net.firedevops.firemud.worldmanagement.v1.GetRoomRequest.newBuilder()
            .setTenantId("1")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("room-antechamber")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(net.firedevops.firemud.worldmanagement.v1.GetRoomResponse value) {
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
    Mockito.verifyNoInteractions(roomService, attestationService);
  }

  @Test
  void getRoomRejectsNonInternalGameplayCaller() {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    WorldDraftDesignDigestService digestService = Mockito.mock(WorldDraftDesignDigestService.class);
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext("test-account", List.of(), Map.of("9", List.of("tenantAdmin")));
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            digestService,
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    AtomicReference<net.firedevops.firemud.worldmanagement.v1.GetRoomResponse> ref =
        new AtomicReference<>();
    service.getRoom(
        net.firedevops.firemud.worldmanagement.v1.GetRoomRequest.newBuilder()
            .setTenantId("1")
            .setSessionAttestation("probe")
            .setRoomInstance(
                RoomInstanceRef.newBuilder()
                    .setGameInstanceId("41")
                    .setRoomInstanceId("R-1")
                    .build())
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(net.firedevops.firemud.worldmanagement.v1.GetRoomResponse value) {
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
  void requireTenantAccessWhenPresentRejectsMalformedCurrentAccountClaim() throws Exception {
    PingService pingService = Mockito.mock(PingService.class);
    RoomService roomService = Mockito.mock(RoomService.class);
    MeterRegistry meterRegistry = new SimpleMeterRegistry();
    SessionContext.setContext("not-a-long", List.of(), Map.of());
    WorldManagementGrpcService service =
        new WorldManagementGrpcService(
            pingService,
            roomService,
            Mockito.mock(WorldInstanceActivationService.class),
            Mockito.mock(WorldDraftDesignDigestService.class),
            Mockito.mock(WorldDesignMutationService.class),
            Mockito.mock(WorldUpgradeValidationService.class),
            Mockito.mock(GameplaySessionAttestationService.class),
            meterRegistry,
            new ObjectMapper(),
            (PublicationReadGuard) null);

    InvocationTargetException thrown =
        assertThrows(
            InvocationTargetException.class,
            () -> {
              var method =
                  WorldManagementGrpcService.class.getDeclaredMethod(
                      "requireTenantAccessWhenPresent", Long.class);
              method.setAccessible(true);
              method.invoke(service, 1L);
            });

    ResponseStatusException responseStatusException =
        assertInstanceOf(ResponseStatusException.class, thrown.getCause());
    assertEquals(HttpStatus.FORBIDDEN, responseStatusException.getStatusCode());
  }
}
