package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.testing.AuthoringFixtures;
import net.firedevops.firemud.gamedesign.dto.CompleteLaunchBindingDto;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.service.GameAuthoredHelpTopicService;
import net.firedevops.firemud.gamedesign.service.LaunchDescriptorService;
import net.firedevops.firemud.gamedesign.service.PingService;
import net.firedevops.firemud.gamedesign.service.RevisionService;
import net.firedevops.firemud.gamedesign.service.SettingsAuthorityService;
import net.firedevops.firemud.gamedesign.service.TemplateRemapSetService;
import net.firedevops.firemud.gamedesign.service.VersionAssetArtifactService;
import net.firedevops.firemud.gamedesign.service.VersionService;
import net.firedevops.firemud.gamedesign.v1.CompareAndSetVersionStateRequest;
import net.firedevops.firemud.gamedesign.v1.CompareAndSetVersionStateResponse;
import net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import net.firedevops.firemud.gamedesign.v1.GetPublishedReleaseBundleRequest;
import net.firedevops.firemud.gamedesign.v1.GetPublishedReleaseBundleResponse;
import net.firedevops.firemud.gamedesign.v1.GetVersionAssetArtifactStateRequest;
import net.firedevops.firemud.gamedesign.v1.GetVersionAssetArtifactStateResponse;
import net.firedevops.firemud.gamedesign.v1.GetVersionStateRequest;
import net.firedevops.firemud.gamedesign.v1.GetVersionStateResponse;
import net.firedevops.firemud.gamedesign.v1.ListVersionsRequest;
import net.firedevops.firemud.gamedesign.v1.ListVersionsResponse;
import net.firedevops.firemud.gamedesign.v1.WorldPendingLaunchReadScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

class GameDesignGrpcServiceAuthTest {
  private static final String WORKLOAD_NAMESPACE = "test";

  @AfterEach
  void tearDown() {
    SessionContext.clear();
  }

  @Test
  void versionStateMutationDeniesPlayerBeforeOwnerRead() {
    VersionService versionService = Mockito.mock(VersionService.class);
    GameDesignGrpcService service =
        new GameDesignGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RevisionService.class),
            versionService,
            Mockito.mock(LaunchDescriptorService.class),
            Mockito.mock(CompleteLaunchBindingService.class),
            Mockito.mock(TemplateRemapSetService.class),
            Mockito.mock(VersionAssetArtifactService.class),
            Mockito.mock(SettingsAuthorityService.class),
            Mockito.mock(GameAuthoredHelpTopicService.class),
            new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty()),
            new SimpleMeterRegistry());
    SessionContext.setContext("1", List.of("player"), Map.of());
    AtomicReference<CompareAndSetVersionStateResponse> response = new AtomicReference<>();
    service.compareAndSetVersionState(
        CompareAndSetVersionStateRequest.newBuilder()
            .setTenantId("1")
            .setVersionId(7L)
            .setExpectedVersionStateEpoch(1L)
            .setNewState(
                net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                    .VERSION_LIFECYCLE_STATE_RETIRED)
            .build(),
        new StreamObserver<>() {
          @Override
          public void onNext(CompareAndSetVersionStateResponse value) {
            response.set(value);
          }

          @Override
          public void onError(Throwable throwable) {}

          @Override
          public void onCompleted() {}
        });
    assertEquals("PERMISSION_DENIED", response.get().getError().getCode());
    Mockito.verifyNoInteractions(versionService);
  }

  @Test
  void adminMethodsReturnPermissionDeniedErrorDetail() {
    SessionContext.setContext("1", List.of("player"), Map.of());
    GameDesignGrpcService service =
        new GameDesignGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RevisionService.class),
            Mockito.mock(VersionService.class),
            Mockito.mock(LaunchDescriptorService.class),
            Mockito.mock(CompleteLaunchBindingService.class),
            Mockito.mock(TemplateRemapSetService.class),
            Mockito.mock(VersionAssetArtifactService.class),
            Mockito.mock(SettingsAuthorityService.class),
            Mockito.mock(GameAuthoredHelpTopicService.class),
            new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty()),
            new SimpleMeterRegistry());

    AtomicReference<ListVersionsResponse> ref = new AtomicReference<>();
    service.listVersions(
        ListVersionsRequest.newBuilder().setTenantId("1").build(),
        new StreamObserver<>() {
          @Override
          public void onNext(ListVersionsResponse value) {
            ref.set(value);
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        });

    assertNotNull(ref.get());
    assertEquals("PERMISSION_DENIED", ref.get().getError().getCode());
    assertEquals("Admin role required", ref.get().getError().getMessage());
  }

  @Test
  void canonicalTenantReadServesOnlySameNamespaceGameSession() {
    var tenant = java.util.UUID.fromString("5b8d4c0e-3a1f-4f6e-9b2d-7c1e0a9f3d21");
    var games = Mockito.mock(net.firedevops.firemud.gamedesign.repository.GameRepository.class);
    Mockito.when(games.findRuntimeTenantIdentityByTenantKey("1"))
        .thenReturn(
            Optional.of(
                new net.firedevops.firemud.gamedesign.repository.GameTenantIdentity(
                    tenant,
                    net.firedevops.firemud.gamedesign.repository.GameTenantIdentity.ProvenanceKind
                        .NEW_GAME_ROW,
                    1L,
                    null)));
    GameDesignGrpcService service =
        newService(
            Mockito.mock(VersionService.class), Mockito.mock(VersionAssetArtifactService.class));
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);
    service.setGameRepository(games);
    var request =
        net.firedevops.firemud.gamedesign.v1.ResolveCanonicalTenantRequest.newBuilder()
            .setTenantId("1")
            .build();

    AtomicReference<net.firedevops.firemud.gamedesign.v1.ResolveCanonicalTenantResponse> served =
        new AtomicReference<>();
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri(
                    "spiffe://firemud/ns/" + WORKLOAD_NAMESPACE + "/sa/game-session-service")
                .orElseThrow())
        .run(() -> service.resolveCanonicalTenant(request, responseObserver(served)));
    assertEquals(tenant.toString(), served.get().getCanonicalTenantId());

    this.<net.firedevops.firemud.gamedesign.v1.ResolveCanonicalTenantResponse>assertDeniedMatrix(
        observer -> service.resolveCanonicalTenant(request, observer),
        response -> response.getError().getCode(),
        "world-management-service",
        "account-service");
    this.<net.firedevops.firemud.gamedesign.v1.ResolveCanonicalTenantResponse>assertDenied(
        observer -> service.resolveCanonicalTenant(request, observer),
        response -> response.getError().getCode(),
        "game-session-service",
        "other-namespace",
        Identity.PEER);
  }

  @Test
  void publishedReleaseBundleReadDeniesEveryIdentityBeforeOwnerServiceAccess() {
    VersionService versionService = Mockito.mock(VersionService.class);
    GameDesignGrpcService service =
        newService(versionService, Mockito.mock(VersionAssetArtifactService.class));
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);

    this.<GetPublishedReleaseBundleResponse>assertDeniedMatrix(
        observer ->
            service.getPublishedReleaseBundle(
                GetPublishedReleaseBundleRequest.newBuilder()
                    .setTenantId("1")
                    .setVersionId(7L)
                    .build(),
                observer),
        response -> response.getError().getCode(),
        "game-session-service",
        "world-management-service",
        "automation-scripting-service");
    verifyNoInteractions(versionService);
  }

  @Test
  void versionStateReadDeniesEveryIdentityBeforeOwnerServiceAccess() {
    VersionService versionService = Mockito.mock(VersionService.class);
    GameDesignGrpcService service =
        newService(versionService, Mockito.mock(VersionAssetArtifactService.class));
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);

    this.<GetVersionStateResponse>assertDeniedMatrix(
        observer ->
            service.getVersionState(
                GetVersionStateRequest.newBuilder().setTenantId("1").setVersionId(7L).build(),
                observer),
        response -> response.getError().getCode(),
        "game-session-service",
        "world-management-service");
    verifyNoInteractions(versionService);
  }

  @Test
  void versionAssetArtifactStateReadDeniesEveryIdentityBeforeOwnerServiceAccess() {
    VersionAssetArtifactService artifactService = Mockito.mock(VersionAssetArtifactService.class);
    GameDesignGrpcService service = newService(Mockito.mock(VersionService.class), artifactService);
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);

    this.<GetVersionAssetArtifactStateResponse>assertDeniedMatrix(
        observer ->
            service.getVersionAssetArtifactState(
                GetVersionAssetArtifactStateRequest.newBuilder()
                    .setTenantId("1")
                    .setVersionId(7L)
                    .build(),
                observer),
        response -> response.getError().getCode(),
        "game-session-service",
        "world-management-service");
    verifyNoInteractions(artifactService);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false, true, UNAVAILABLE, UNAVAILABLE",
    "true, true, UNAVAILABLE, UNAVAILABLE",
    "true, true, DEADLINE_EXCEEDED, UNAVAILABLE",
    "true, true, RESOURCE_EXHAUSTED, UNAVAILABLE",
    "true, true, FAILED_PRECONDITION, FAILED_PRECONDITION",
    "true, true, UNKNOWN, INTERNAL",
    "true, false, MALFORMED_SCOPE, INVALID_ARGUMENT",
    "true, true, MALFORMED_SCOPE, INVALID_ARGUMENT",
    "true, false, INVALID_OWNER_READBACK, INTERNAL",
    "true, true, INVALID_OWNER_READBACK, INTERNAL",
    "true, true, DESCRIPTOR_MISMATCH, FAILED_PRECONDITION",
    "true, true, ATTESTATION_MISMATCH, FAILED_PRECONDITION",
    "true, true, SNAPSHOT_START_UNAVAILABLE, UNAVAILABLE",
    "true, true, SNAPSHOT_READ_UNAVAILABLE, UNAVAILABLE",
    "true, true, SNAPSHOT_DISCONNECTED, UNAVAILABLE",
    "true, true, SNAPSHOT_FAILURE, INTERNAL",
    "true, true, SNAPSHOT_RELEASE_MISSING, FAILED_PRECONDITION",
    "true, true, SNAPSHOT_INVALID_STATE, INTERNAL"
  })
  void completeLaunchBindingReadDeniesEveryIdentityBeforeOwnerServiceAccess(
      boolean verifierConfigured,
      boolean failureAfterRead,
      String failureKind,
      io.grpc.Status.Code expectedCode) {
    CompleteLaunchBindingService bindingService = Mockito.mock(CompleteLaunchBindingService.class);
    GameDesignGrpcService service =
        new GameDesignGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RevisionService.class),
            Mockito.mock(VersionService.class),
            Mockito.mock(LaunchDescriptorService.class),
            bindingService,
            Mockito.mock(TemplateRemapSetService.class),
            Mockito.mock(VersionAssetArtifactService.class),
            Mockito.mock(SettingsAuthorityService.class),
            Mockito.mock(GameAuthoredHelpTopicService.class),
            new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty()),
            new SimpleMeterRegistry());
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);

    var verifier = Mockito.mock(PendingWorldLaunchReadAuthorizer.class);
    if (verifierConfigured) {
      ReflectionTestUtils.setField(service, "pendingWorldLaunchReadAuthorizer", verifier);
    }
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId("12345678-1234-4234-8234-123456789abc")
            .setCanonicalTenantId("22345678-1234-4234-8234-123456789abc")
            .setWorldSlug("world")
            .setControlPlaneRequestId("request-1")
            .setExpectedRequestDigest("request-digest")
            .setExpectedResultDigest("result-digest")
            .setWorldPendingOperation(
                WorldPendingLaunchReadScope.newBuilder()
                    .setGameInstanceUuid("32345678-1234-4234-8234-123456789abc")
                    .setLaunchDescriptorId("descriptor")
                    .setReleaseAttestationEvidenceDigest("release-digest")
                    // Only the access gate is under test; the owner verifier is mocked.
                    .setPostAuthorizationExecutionTuple(ByteString.copyFromUtf8("unit-test"))
                    .setOwnerMutationId("42345678-1234-4234-8234-123456789abc")
                    .setOwnerAttemptId("52345678-1234-4234-8234-123456789abc")
                    .setOwnerFence(7L))
            .build();
    RpcCall<GetCompleteLaunchBindingResponse> scopedCall =
        observer -> service.getCompleteLaunchBinding(request, observer);
    Function<GetCompleteLaunchBindingResponse, String> errorCode = null;
    assertDeniedMatrix(scopedCall, errorCode, "game-session-service", "entity-management-service");
    assertDenied(
        scopedCall, errorCode, "world-management-service", "other-namespace", Identity.PEER);
    if (verifierConfigured) {
      assertDenied(
          observer ->
              service.getCompleteLaunchBinding(
                  request.toBuilder().clearWorldPendingOperation().build(), observer),
          errorCode,
          "world-management-service",
          WORKLOAD_NAMESPACE,
          Identity.PEER);
    } else {
      assertDenied(
          scopedCall, errorCode, "world-management-service", WORKLOAD_NAMESPACE, Identity.PEER);
    }
    verifyNoInteractions(bindingService, verifier);
    if (verifierConfigured) {
      var scopedWorld =
          GrpcPeerIdentity.parseUri(
                  "spiffe://firemud/ns/" + WORKLOAD_NAMESPACE + "/sa/world-management-service")
              .orElseThrow();
      var denied = Mockito.mock(StreamObserver.class);
      SessionContext.setContext("1", List.of("player"), Map.of());
      try {
        Context.current()
            .withValue(GrpcPeerIdentity.CONTEXT_KEY, scopedWorld)
            .run(() -> scopedCall.invoke(denied));
      } finally {
        SessionContext.clear();
      }
      assertPermissionDenied(denied);
      verifyNoInteractions(bindingService, verifier);

      var descriptor =
          Mockito.mock(
              net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence.class);
      var release =
          Mockito.mock(
              net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence
                  .class);
      var binding =
          Mockito.mock(net.firedevops.firemud.gamedesign.dto.CompleteLaunchBindingDto.class);
      boolean descriptorMismatch = "DESCRIPTOR_MISMATCH".equals(failureKind);
      boolean attestationMismatch = "ATTESTATION_MISMATCH".equals(failureKind);
      Mockito.when(descriptor.launchDescriptorId())
          .thenReturn(descriptorMismatch ? "different-descriptor" : "descriptor");
      Mockito.when(release.evidenceDigest())
          .thenReturn(attestationMismatch ? "different-digest" : "release-digest");
      Mockito.when(binding.descriptor()).thenReturn(descriptor);
      Mockito.when(binding.releaseAttestation()).thenReturn(release);
      var ownerRead =
          Mockito.when(
              bindingService.getCompleteLaunchBinding(
                  Mockito.any(),
                  Mockito.any(),
                  Mockito.anyString(),
                  Mockito.anyString(),
                  Mockito.anyString(),
                  Mockito.anyString()));
      String privateDetail = "private owner failure detail";
      boolean snapshotFailure = failureKind.startsWith("SNAPSHOT_");
      if (snapshotFailure) {
        ownerRead.thenThrow(
            switch (failureKind) {
              case "SNAPSHOT_START_UNAVAILABLE" ->
                  new org.springframework.transaction.CannotCreateTransactionException(
                      privateDetail);
              case "SNAPSHOT_READ_UNAVAILABLE" ->
                  new org.springframework.dao.DataAccessResourceFailureException(privateDetail);
              case "SNAPSHOT_DISCONNECTED" ->
                  new org.jooq.exception.DataAccessException(
                      privateDetail, new java.sql.SQLException(privateDetail, "08006"));
              case "SNAPSHOT_RELEASE_MISSING" ->
                  new IllegalArgumentException(
                      "COMPLETE_LAUNCH_BINDING_RELEASE_BUNDLE_NOT_FOUND: " + privateDetail);
              case "SNAPSHOT_INVALID_STATE" -> new IllegalArgumentException(privateDetail);
              default -> new IllegalStateException(privateDetail);
            });
      } else {
        ownerRead.thenReturn(binding);
      }
      RuntimeException injected =
          switch (failureKind) {
            case "DESCRIPTOR_MISMATCH",
                "ATTESTATION_MISMATCH",
                "SNAPSHOT_START_UNAVAILABLE",
                "SNAPSHOT_READ_UNAVAILABLE",
                "SNAPSHOT_DISCONNECTED",
                "SNAPSHOT_FAILURE",
                "SNAPSHOT_RELEASE_MISSING",
                "SNAPSHOT_INVALID_STATE" ->
                null;
            case "MALFORMED_SCOPE" -> new IllegalArgumentException(privateDetail);
            case "INVALID_OWNER_READBACK" -> new IllegalStateException(privateDetail);
            default ->
                io.grpc.Status.fromCode(io.grpc.Status.Code.valueOf(failureKind))
                    .withDescription(privateDetail)
                    .asRuntimeException();
          };
      if (injected != null) {
        if (failureAfterRead) {
          Mockito.doNothing().doThrow(injected).when(verifier).verify(request);
        } else {
          Mockito.doThrow(injected).when(verifier).verify(request);
        }
      }

      var failure = new AtomicReference<Throwable>();
      var observer = Mockito.mock(StreamObserver.class);
      Mockito.doAnswer(
              call -> {
                failure.set(call.getArgument(0));
                return null;
              })
          .when(observer)
          .onError(Mockito.any());
      var world =
          GrpcPeerIdentity.parseUri(
                  "spiffe://firemud/ns/" + WORKLOAD_NAMESPACE + "/sa/world-management-service")
              .orElseThrow();
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, world)
          .run(() -> service.getCompleteLaunchBinding(request, observer));
      Mockito.verify(verifier, Mockito.times(failureAfterRead && injected != null ? 2 : 1))
          .verify(request);
      if (!failureAfterRead) {
        verifyNoInteractions(bindingService);
      } else if (descriptorMismatch || attestationMismatch || snapshotFailure) {
        Mockito.verify(bindingService)
            .getCompleteLaunchBinding(
                Mockito.any(),
                Mockito.any(),
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.anyString());
      }
      Mockito.verify(observer, Mockito.never()).onNext(Mockito.any());
      Mockito.verify(observer, Mockito.never()).onCompleted();
      var status = io.grpc.Status.fromThrowable(failure.get());
      assertEquals(expectedCode, status.getCode());
      assertFalse(status.getDescription().contains(privateDetail));
    }
  }

  @Test
  void completeLaunchBindingReturnsExactBindingAfterScopedWorldRevalidation() throws Exception {
    var retained = AuthoringFixtures.lifecycleEvidence("PREPARING", 1L);
    var descriptor = retained.launchBinding().descriptor();
    var release = retained.launchBinding().releaseAttestation();
    var verifier = Mockito.mock(PendingWorldLaunchReadAuthorizer.class);
    var owner = Mockito.mock(CompleteLaunchBindingService.class);
    var service =
        new GameDesignGrpcService(
            Mockito.mock(PingService.class),
            Mockito.mock(RevisionService.class),
            Mockito.mock(VersionService.class),
            Mockito.mock(LaunchDescriptorService.class),
            owner,
            Mockito.mock(TemplateRemapSetService.class),
            Mockito.mock(VersionAssetArtifactService.class),
            Mockito.mock(SettingsAuthorityService.class),
            Mockito.mock(GameAuthoredHelpTopicService.class),
            new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty()),
            new SimpleMeterRegistry());
    ReflectionTestUtils.setField(service, "workloadNamespace", WORKLOAD_NAMESPACE);
    ReflectionTestUtils.setField(service, "pendingWorldLaunchReadAuthorizer", verifier);

    var readId = retained.request().readRequestId();
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId(readId.toString())
            .setCanonicalTenantId(descriptor.canonicalTenantId().toString())
            .setWorldSlug(descriptor.worldSlug())
            .setControlPlaneRequestId(descriptor.controlPlaneRequestId())
            .setExpectedRequestDigest(descriptor.requestDigest())
            .setExpectedResultDigest(descriptor.resultDigest())
            .setWorldPendingOperation(
                WorldPendingLaunchReadScope.newBuilder()
                    .setGameInstanceUuid(retained.request().canonicalGameInstanceId().toString())
                    .setLaunchDescriptorId(descriptor.launchDescriptorId())
                    .setReleaseAttestationEvidenceDigest(release.evidenceDigest())
                    // The handler test uses the existing owner-verifier double, not an owner token.
                    .setPostAuthorizationExecutionTuple(ByteString.copyFromUtf8("unit-test"))
                    .setOwnerMutationId("42345678-1234-4234-8234-123456789abc")
                    .setOwnerAttemptId("52345678-1234-4234-8234-123456789abc")
                    .setOwnerFence(7L))
            .build();
    Mockito.when(
            owner.getCompleteLaunchBinding(
                readId,
                descriptor.canonicalTenantId(),
                descriptor.worldSlug(),
                descriptor.controlPlaneRequestId(),
                descriptor.requestDigest(),
                descriptor.resultDigest()))
        .thenReturn(new CompleteLaunchBindingDto(descriptor, release));

    var world =
        GrpcPeerIdentity.parseUri(
                "spiffe://firemud/ns/" + WORKLOAD_NAMESPACE + "/sa/world-management-service")
            .orElseThrow();
    StreamObserver<GetCompleteLaunchBindingResponse> observer = Mockito.mock();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, world)
        .run(() -> service.getCompleteLaunchBinding(request, observer));
    var calls = Mockito.inOrder(verifier, owner, observer);
    calls.verify(verifier).verify(request);
    calls
        .verify(owner)
        .getCompleteLaunchBinding(
            readId,
            descriptor.canonicalTenantId(),
            descriptor.worldSlug(),
            descriptor.controlPlaneRequestId(),
            descriptor.requestDigest(),
            descriptor.resultDigest());
    calls.verify(verifier).verify(request);
    var capturedResponse =
        org.mockito.ArgumentCaptor.forClass(GetCompleteLaunchBindingResponse.class);
    calls.verify(observer).onNext(capturedResponse.capture());
    calls.verify(observer).onCompleted();
    calls.verifyNoMoreInteractions();
    Mockito.verifyNoMoreInteractions(observer);
    var response = capturedResponse.getValue();
    assertNotNull(response);
    assertFalse(response.hasError());
    assertEquals(readId.toString(), response.getRequestId());
    assertEquals(
        descriptor.resultDigest(),
        response.getLaunchDescriptor().getAuthoredWorldBinding().getResultDigest());
    assertEquals(release.evidenceDigest(), response.getReleaseAttestation().getEvidenceDigest());
  }

  private GameDesignGrpcService newService(
      VersionService versionService, VersionAssetArtifactService artifactService) {
    return new GameDesignGrpcService(
        Mockito.mock(PingService.class),
        Mockito.mock(RevisionService.class),
        versionService,
        Mockito.mock(LaunchDescriptorService.class),
        Mockito.mock(CompleteLaunchBindingService.class),
        Mockito.mock(TemplateRemapSetService.class),
        artifactService,
        Mockito.mock(SettingsAuthorityService.class),
        Mockito.mock(GameAuthoredHelpTopicService.class),
        new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty()),
        new SimpleMeterRegistry());
  }

  private <R> void assertDeniedMatrix(
      RpcCall<R> call, Function<R, String> errorCode, String... candidateServices) {
    for (String candidate : candidateServices) {
      assertDenied(call, errorCode, candidate, WORKLOAD_NAMESPACE, Identity.PEER);
      assertDenied(call, errorCode, candidate, "other-namespace", Identity.PEER);
    }
    assertDenied(call, errorCode, "logging-admin-service", WORKLOAD_NAMESPACE, Identity.PEER);
    assertDenied(call, errorCode, null, null, Identity.ADMIN);
    assertDenied(call, errorCode, null, null, Identity.OPERATOR);
    assertDenied(call, errorCode, null, null, Identity.BEARER_WITHOUT_PEER);
    assertDenied(call, errorCode, null, null, Identity.ANONYMOUS);
  }

  private <R> void assertDenied(
      RpcCall<R> call,
      Function<R, String> errorCode,
      String service,
      String namespace,
      Identity identity) {
    SessionContext.clear();
    switch (identity) {
      case ADMIN -> SessionContext.setContext("1", List.of("admin"), Map.of());
      case OPERATOR -> SessionContext.setContext("1", List.of("operator"), Map.of());
      case BEARER_WITHOUT_PEER ->
          SessionContext.setContext(
              null, List.of(), Map.of(), true, "game-session-service", "gs-bearer");
      case PEER, ANONYMOUS -> {}
    }

    AtomicReference<R> response = new AtomicReference<>();
    @SuppressWarnings("unchecked")
    StreamObserver<R> transport = errorCode == null ? Mockito.mock(StreamObserver.class) : null;
    Runnable operation =
        () -> call.invoke(transport == null ? responseObserver(response) : transport);
    if (identity == Identity.PEER) {
      GrpcPeerIdentity peer =
          GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/" + service)
              .orElseThrow();
      Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).run(operation);
    } else {
      Context.ROOT.run(operation);
    }

    if (transport != null) {
      assertPermissionDenied(transport);
    } else {
      assertNotNull(response.get());
      assertEquals("PERMISSION_DENIED", errorCode.apply(response.get()));
    }
  }

  private void assertPermissionDenied(StreamObserver<?> observer) {
    var error = org.mockito.ArgumentCaptor.forClass(Throwable.class);
    Mockito.verify(observer).onError(error.capture());
    Mockito.verify(observer, Mockito.never()).onNext(Mockito.any());
    Mockito.verify(observer, Mockito.never()).onCompleted();
    assertEquals(
        io.grpc.Status.Code.PERMISSION_DENIED,
        io.grpc.Status.fromThrowable(error.getValue()).getCode());
  }

  private <R> StreamObserver<R> responseObserver(AtomicReference<R> response) {
    return new StreamObserver<>() {
      @Override
      public void onNext(R value) {
        response.set(value);
      }

      @Override
      public void onError(Throwable t) {}

      @Override
      public void onCompleted() {}
    };
  }

  @FunctionalInterface
  private interface RpcCall<R> {
    void invoke(StreamObserver<R> observer);
  }

  private enum Identity {
    PEER,
    ADMIN,
    OPERATOR,
    BEARER_WITHOUT_PEER,
    ANONYMOUS
  }
}
