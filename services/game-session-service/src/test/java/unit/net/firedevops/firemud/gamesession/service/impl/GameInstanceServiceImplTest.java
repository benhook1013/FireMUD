package net.firedevops.firemud.gamesession.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.v1.GetPublishedReleaseBundleResponse;
import net.firedevops.firemud.gamedesign.v1.GetVersionAssetArtifactStateResponse;
import net.firedevops.firemud.gamedesign.v1.LaunchDescriptor;
import net.firedevops.firemud.gamedesign.v1.PublishedReleaseBundle;
import net.firedevops.firemud.gamedesign.v1.ResolveLaunchDescriptorResponse;
import net.firedevops.firemud.gamesession.client.GameDesignClient;
import net.firedevops.firemud.gamesession.client.WorldManagementClient;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidenceTestFixture;
import net.firedevops.firemud.gamesession.dto.GameInstanceDto;
import net.firedevops.firemud.gamesession.dto.StartSessionRequest;
import net.firedevops.firemud.gamesession.entity.GameInstance;
import net.firedevops.firemud.gamesession.mapper.GameInstanceMapper;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.service.RunOwnedWorldActivationUncertainException;
import net.firedevops.firemud.gamesession.service.SessionStateService;
import net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class GameInstanceServiceImplTest {
  private static final String OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF =
      "6bf9e6d0-7f6b-4c85-b75e-d65949694f13";

  private GameInstanceRepository repository;
  private GameInstanceMapper mapper;
  private SessionStateService stateService;
  private GameDesignClient gameDesignClient;
  private WorldManagementClient worldManagementClient;
  private SimpleMeterRegistry meterRegistry;
  private GameInstanceServiceImpl service;
  private Map<Long, GameInstance> store;
  private AtomicLong nextId;
  private String runOwnedBundleRefOverride;
  private LaunchDescriptor runOwnedDescriptorOverride;

  @Test
  void legacyDtoConstructorRejectsNonblankPatchWithoutCompleteTuple() {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new GameInstanceDto(
                    7L,
                    1L,
                    "runtime-1",
                    "patch-1",
                    3L,
                    "launch-1",
                    11L,
                    12L,
                    13L,
                    "generation-1",
                    42L,
                    "RUNNING"));

    assertEquals(
        "scriptPatchVersion requires scriptPatchBaseVersionId, scriptPinEpoch, and script pin"
            + " owner request id",
        exception.getMessage());
  }

  @BeforeEach
  void setup() {
    repository = mock(GameInstanceRepository.class);
    mapper = mock(GameInstanceMapper.class);
    stateService = mock(SessionStateService.class);
    gameDesignClient = mock(GameDesignClient.class);
    worldManagementClient = mock(WorldManagementClient.class);
    meterRegistry = new SimpleMeterRegistry();
    store = new HashMap<>();
    nextId = new AtomicLong(10L);
    runOwnedBundleRefOverride = null;
    runOwnedDescriptorOverride = null;
    service =
        new GameInstanceServiceImpl(
            repository,
            mapper,
            stateService,
            gameDesignClient,
            null,
            worldManagementClient,
            null,
            null,
            meterRegistry,
            immediateTransactionOperations());
    configureRepositoryPersistence();
    configureMapper();
    configureLaunchPreflight();
    configureWorldActivation();
  }

  @Test
  void startSessionSavesState() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-1", 42L);

    GameInstanceDto dto = service.startSession(request);

    assertEquals("RUNNING", dto.status());
    verify(repository, never()).findFirstByTenantIdAndOwnerAccountIdAndStatus(1L, 42L, "RUNNING");
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(2)).saveState(states.capture());
    assertEquals("STARTING", states.getAllValues().get(0).status());
    assertEquals("RUNNING", states.getAllValues().get(1).status());
    assertNull(store.get(10L).getScriptPinEpoch());
    ArgumentCaptor<String> publishedReleaseBundleRef = ArgumentCaptor.forClass(String.class);
    verify(worldManagementClient)
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            publishedReleaseBundleRef.capture(),
            anyLong(),
            any());
    assertEquals(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF, publishedReleaseBundleRef.getValue());
  }

  @Test
  void legacyNumericLaunchFailsClosedBeforeMutation() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-numeric-launch", 42L);
    when(gameDesignClient.resolveLaunchDescriptor(
            request.tenantId(), request.gameTemplateId(), request.controlPlaneRequestId()))
        .thenReturn(
            ResolveLaunchDescriptorResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("AUTHORED_WORLD_LAUNCH_BINDING_REQUIRED")
                        .setMessage(
                            "Canonical authored-world source binding is required to resolve a launch descriptor")
                        .build())
                .build());

    assertNumericLaunchDeniedWithoutMutation(request);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "123e4567-e89b-12d3-a456-426614174000"})
  void canonicalTenantUuidCannotBeCoercedIntoLegacyNumericLaunchAuthority(String legacyTenantId) {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-canonical-tenant", 42L);
    doReturn(
            ResolveLaunchDescriptorResponse.newBuilder()
                .setLaunchDescriptor(
                    net.firedevops.firemud.gamedesign.v1.LaunchDescriptor.newBuilder()
                        .setLaunchDescriptorId("ld-cp-canonical-tenant")
                        .setCanonicalTenantId("123e4567-e89b-12d3-a456-426614174000")
                        .setTenantId(legacyTenantId)
                        .setGameTemplateId(request.gameTemplateId())
                        .setControlPlaneRequestId(request.controlPlaneRequestId())
                        .setVersionId(11L)
                        .setScriptPatchVersion("")
                        .setRuntimeFlagsJson("{}")
                        .setGenerationConfigRevision("genrev-11")
                        .setVersionStateEpoch(77L)
                        .setReleaseBundleId(77L)
                        .setPublishedReleaseBundleRef("prb:1:11:77")
                        .build())
                .build())
        .when(gameDesignClient)
        .resolveLaunchDescriptor(
            request.tenantId(), request.gameTemplateId(), request.controlPlaneRequestId());

    Map<Long, GameInstance> before = new HashMap<>();
    store.forEach((id, instance) -> before.put(id, copyOf(instance)));
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals("tenantId must be numeric", error.getMessage());
    org.assertj.core.api.Assertions.assertThat(store).usingRecursiveComparison().isEqualTo(before);
    verify(gameDesignClient)
        .resolveLaunchDescriptor(
            request.tenantId(), request.gameTemplateId(), request.controlPlaneRequestId());
    verifyNoMoreInteractions(gameDesignClient);
    verifyNoInteractions(repository, worldManagementClient, stateService);
  }

  @Test
  void runOwnedInitialLaunchExactRetryReturnsSameActiveTargetWithoutReplayingActivation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    configureRunOwnedWorld(request);

    var first = service.startRunOwnedInitialLaunch(request, launchEvidence(request));
    clearInvocations(stateService, worldManagementClient);
    var retry = service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertEquals(first.gameInstance().id(), retry.gameInstance().id());
    assertEquals(10L, retry.gameInstance().id());
    assertEquals(11L, retry.gameInstance().versionId());
    assertEquals(2L, retry.activeLifecycleEpoch());
    assertEquals("RUNNING", store.get(10L).getStatus());
    assertEquals(1L, store.get(10L).getRunOwnedStartPreparingEpoch());
    assertEquals(2L, store.get(10L).getRunOwnedStartActiveEpoch());
    assertEquals(64, store.get(10L).getRunOwnedStartRequestDigest().length());
    ArgumentCaptor<GameInstanceDto> repairedState = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(repairedState.capture());
    assertEquals("RUNNING", repairedState.getValue().status());
    verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    verifyNoMoreInteractions(worldManagementClient);
  }

  @Test
  void runOwnedLaunchUsesOpaqueOwnerReferenceWithoutCallingDeniedReadRpcs() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    String opaqueBundleRef = "gds:owner-ref:immutable-release-77";
    runOwnedBundleRefOverride = opaqueBundleRef;
    configureRunOwnedWorld(request);

    service.startRunOwnedInitialLaunch(
        request,
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
            request, sourceEvidence(request), opaqueBundleRef));

    ArgumentCaptor<String> preparedBundleRef = ArgumentCaptor.forClass(String.class);
    verify(worldManagementClient)
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            preparedBundleRef.capture(),
            anyLong(),
            any());
    assertEquals(opaqueBundleRef, preparedBundleRef.getValue());
    assertEquals(opaqueBundleRef, store.get(10L).getRunOwnedStartPublishedReleaseBundleRef());
    verify(gameDesignClient, never()).getPublishedReleaseBundle(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionAssetArtifactState(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionState(anyLong(), anyLong());
  }

  @Test
  void runOwnedLaunchRejectsDifferentValidResolveDescriptorBeforeMutation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    var ownerEvidence = launchEvidence(request);
    runOwnedDescriptorOverride =
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
                request, sourceEvidence(request), "gds:owner-ref:different-release")
            .launchDescriptor();
    assertFalse(
        ownerEvidence
            .launchDescriptor()
            .getAuthoredWorldBinding()
            .getResultDigest()
            .equals(runOwnedDescriptorOverride.getAuthoredWorldBinding().getResultDigest()));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.startRunOwnedInitialLaunch(request, ownerEvidence));

    assertEquals(
        "RUN_OWNED_LAUNCH_DESCRIPTOR_MISMATCH: resolved descriptor differs from the immutable"
            + " owner receipt descriptor",
        error.getMessage());
    verifyNoInteractions(stateService, worldManagementClient);
    verify(gameDesignClient, never()).getPublishedReleaseBundle(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionAssetArtifactState(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionState(anyLong(), anyLong());
  }

  @Test
  void runOwnedLaunchRejectsOwnerVersionEpochMismatchBeforeWorldPreparation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    var original = launchEvidence(request);
    var changed =
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
            request,
            sourceEvidence(request),
            original.publishedReleaseBundle(),
            original.versionAssetArtifactState(),
            original.versionState().toBuilder().setVersionStateEpoch(78L).build());

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.startRunOwnedInitialLaunch(request, changed));

    assertEquals(
        "RUN_OWNED_LAUNCH_DESCRIPTOR_MISMATCH: resolved descriptor differs from the immutable"
            + " owner receipt descriptor",
        error.getMessage());
    assertTrue(store.isEmpty());
    verifyNoInteractions(stateService, worldManagementClient);
  }

  @Test
  void runOwnedLaunchRejectsUnrecognizedOwnerVersionStateBeforeWorldPreparation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    var original = launchEvidence(request);
    var unchecked =
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.createUncheckedForServicePreflightTests(
            request,
            sourceEvidence(request),
            original.publishedReleaseBundle(),
            original.versionAssetArtifactState(),
            original.versionState().toBuilder().setVersionStateValue(999).build());

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.startRunOwnedInitialLaunch(request, unchecked));

    assertEquals(
        "RUN_OWNED_LAUNCH_READ_EVIDENCE_MISMATCH: owner snapshot differs from the exact launch descriptor",
        error.getMessage());
    verifyNoInteractions(worldManagementClient);
    verify(gameDesignClient, never()).getPublishedReleaseBundle(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionAssetArtifactState(anyLong(), anyLong());
    verify(gameDesignClient, never()).getVersionState(anyLong(), anyLong());
  }

  @Test
  void runOwnedLaunchRejectsOwnerVersionIdentityMismatchBeforeWorldPreparation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    var original = launchEvidence(request);
    var changed =
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
            request,
            sourceEvidence(request),
            original.publishedReleaseBundle().toBuilder()
                .setVersionId(12L)
                .setCanonicalVersionId("10000000-0000-4000-8000-000000000012")
                .build(),
            original.versionAssetArtifactState().toBuilder().setVersionId(12L).build(),
            original.versionState().toBuilder().setVersionId(12L).build());

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.startRunOwnedInitialLaunch(request, changed));

    assertEquals(
        "RUN_OWNED_LAUNCH_DESCRIPTOR_MISMATCH: resolved descriptor differs from the immutable"
            + " owner receipt descriptor",
        error.getMessage());
    assertTrue(store.isEmpty());
    verifyNoInteractions(stateService, worldManagementClient);
  }

  @Test
  void runOwnedRunningRetryRejectsContradictoryPreparingWorldWithoutRuntimeMutation() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = configureRunOwnedWorld(request);
    service.startRunOwnedInitialLaunch(request, launchEvidence(request));
    clearInvocations(stateService, worldManagementClient);
    worldState.set(
        runOwnedWorldSnapshot(
            request,
            10L,
            1L,
            WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING));

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals(
        "RUN_OWNED_INITIAL_LAUNCH_STATE_MISMATCH: running owner row is not ACTIVE in World",
        error.getMessage());
    assertEquals("RUNNING", store.get(10L).getStatus());
    assertEquals(2L, store.get(10L).getRunOwnedStartActiveEpoch());
    verifyNoInteractions(stateService);
    verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    verifyNoMoreInteractions(worldManagementClient);
  }

  @Test
  void runOwnedInitialLaunchRetryReconcilesAmbiguousPrepareOnTheSameInstance() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = configureRunOwnedWorld(request);
    AtomicInteger prepareCalls = new AtomicInteger();
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenAnswer(invocation -> {
          if (prepareCalls.getAndIncrement() == 0) {
            worldState.set(
                runOwnedWorldSnapshot(
                    request,
                    invocation.getArgument(1, Long.class),
                    1L,
                    WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING));
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          }
          return net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
              .setWorldInstance(worldState.get())
              .build();
        });

    IllegalStateException pending =
        assertThrows(
            IllegalStateException.class,
            () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals("world preparation authority unavailable", pending.getMessage());
    assertEquals(1, store.size());
    assertEquals(10L, store.get(10L).getId());
    assertNull(store.get(10L).getRunOwnedStartPreparingEpoch());

    var resumed = service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertEquals(10L, resumed.gameInstance().id());
    assertEquals(2L, resumed.activeLifecycleEpoch());
    assertEquals(1, store.size());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(worldManagementClient, times(2))
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
  }

  @Test
  void runOwnedInitialLaunchResumesRecordedPreparingEpochWithoutPreparingAgain() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    var worldState = configureRunOwnedWorld(request);
    doThrow(new IllegalStateException("lifecycle read temporarily unavailable"))
        .doAnswer(invocation ->
            GetWorldInstanceLifecycleResponse.newBuilder()
                .setWorldInstance(worldState.get())
                .build())
        .when(worldManagementClient)
        .getWorldInstanceLifecycle(1L, 10L);

    assertThrows(
        IllegalStateException.class,
        () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));
    assertEquals("STARTING", store.get(10L).getStatus());
    assertEquals(1L, store.get(10L).getRunOwnedStartPreparingEpoch());
    assertNull(store.get(10L).getRunOwnedStartActiveEpoch());

    var resumed = service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertEquals(10L, resumed.gameInstance().id());
    assertEquals(2L, resumed.activeLifecycleEpoch());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(worldManagementClient, times(1))
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
    verify(worldManagementClient, times(1)).activatePreparedWorldInstance(1L, 10L, 1L);
  }

  @Test
  void runOwnedInitialLaunchRetryReconcilesAmbiguousActivationOnTheSameInstance() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = configureRunOwnedWorld(request);
    var transportFailure = Status.DEADLINE_EXCEEDED.asRuntimeException();
    doThrow(transportFailure)
        .doAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setWorldInstance(worldState.get())
                .build())
        .when(worldManagementClient)
        .activatePreparedWorldInstance(1L, 10L, 1L);

    IllegalStateException pending =
        assertThrows(
            IllegalStateException.class,
            () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals("world activation authority unavailable", pending.getMessage());
    assertEquals(RunOwnedWorldActivationUncertainException.class, pending.getClass());
    assertEquals(transportFailure, pending.getCause());
    assertEquals("STARTING", store.get(10L).getStatus());
    assertEquals(1L, store.get(10L).getRunOwnedStartPreparingEpoch());
    assertNull(store.get(10L).getRunOwnedStartActiveEpoch());
    worldState.set(
        runOwnedWorldSnapshot(
            request, 10L, 2L, WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE));

    var resumed = service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertEquals(10L, resumed.gameInstance().id());
    assertEquals(2L, resumed.activeLifecycleEpoch());
    assertEquals(1, store.size());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(worldManagementClient, times(2)).activatePreparedWorldInstance(1L, 10L, 1L);
    verify(repository, never()).deleteById(10L);
  }

  @Test
  void runOwnedInitialLaunchKeepsStartingAfterExplicitActivationRefusal() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    configureRunOwnedWorld(request);
    doReturn(
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_ACTIVATION_REFUSED")
                        .setMessage("activation refused")
                        .build())
                .build())
        .when(worldManagementClient)
        .activatePreparedWorldInstance(1L, 10L, 1L);

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals(IllegalStateException.class, refused.getClass());
    assertEquals("WORLD_ACTIVATION_REFUSED: activation refused", refused.getMessage());
    assertEquals("STARTING", store.get(10L).getStatus());
    assertEquals(1L, store.get(10L).getRunOwnedStartPreparingEpoch());
    assertNull(store.get(10L).getRunOwnedStartActiveEpoch());
    verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    var states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(states.capture());
    assertEquals("STARTING", states.getValue().status());
  }

  @Test
  void runOwnedInitialLaunchRequestIdConflictsOnChangedOwnerOrTemplate() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    configureRunOwnedWorld(request);
    service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertThrows(
        IllegalStateException.class,
        () ->
            service.startRunOwnedInitialLaunch(
                new StartSessionRequest(
                    1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 43L),
                launchEvidence(request)));
    assertThrows(
        IllegalStateException.class,
        () ->
            service.startRunOwnedInitialLaunch(
                new StartSessionRequest(
                    1L, 4L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L),
                launchEvidence(
                    new StartSessionRequest(
                        1L,
                        4L,
                        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(),
                        42L))));

    assertEquals(1, store.size());
    assertEquals(10L, store.get(10L).getId());
    verify(worldManagementClient, times(1))
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
  }

  @Test
  void runOwnedInitialLaunchRequestIdConflictsOnChangedAuthoredWorldSource() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    configureRunOwnedWorld(request);
    service.startRunOwnedInitialLaunch(request, launchEvidence(request));

    assertThrows(
        IllegalStateException.class,
        () ->
            service.startRunOwnedInitialLaunch(
                request, launchEvidence(request, sourceEvidence(request, 30L))));
    assertThrows(
        IllegalStateException.class,
        () ->
            service.startRunOwnedInitialLaunch(
                request,
                launchEvidence(
                    request,
                    sourceEvidence(
                        request, 29L, UUID.fromString("8f38bd13-8198-40f9-9daa-2373de047b1c")))));

    assertEquals(1, store.size());
    verify(worldManagementClient, times(1))
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
  }

  @Test
  void runOwnedInitialLaunchRequestIdConflictsOnChangedOwnerReadSnapshot() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    configureRunOwnedWorld(request);
    var original = launchEvidence(request);
    service.startRunOwnedInitialLaunch(request, original);
    var changed =
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
            request,
            sourceEvidence(request),
            original.publishedReleaseBundle().toBuilder()
                .setPublishWorkflowId("publish-11-replayed-with-changed-input")
                .build(),
            original.versionAssetArtifactState(),
            original.versionState());

    assertThrows(
        IllegalStateException.class, () -> service.startRunOwnedInitialLaunch(request, changed));

    assertEquals(1, store.size());
    verify(worldManagementClient, times(1))
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
  }

  @Test
  void runOwnedInitialLaunchRejectsWorldDescriptorMismatchAndRetainsIdentity() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = configureRunOwnedWorld(request);
    doAnswer(invocation ->
            GetWorldInstanceLifecycleResponse.newBuilder()
                .setWorldInstance(
                    worldState.get().toBuilder()
                        .setPublishedReleaseBundleRef("prb:1:11:78")
                        .build())
                .build())
        .when(worldManagementClient)
        .getWorldInstanceLifecycle(anyLong(), anyLong());

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals(
        "WORLD_AUTHORITY_DESCRIPTOR_MISMATCH: lifecycle readback differs from the resolved launch descriptor",
        error.getMessage());
    assertEquals(1, store.size());
    assertEquals("STARTING", store.get(10L).getStatus());
    assertEquals(1L, store.get(10L).getRunOwnedStartPreparingEpoch());
    verify(worldManagementClient, never())
        .activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
  }

  @Test
  void runOwnedInitialLaunchRetainsTerminalIdentityAfterPreActivationFailure() {
    StartSessionRequest request =
        new StartSessionRequest(
            1L, 3L, RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(), 42L);
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = configureRunOwnedWorld(request);
    worldState.set(
        runOwnedWorldSnapshot(
            request,
            10L,
            2L,
            WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_FAILED_PRE_ACTIVATION));

    assertThrows(
        IllegalStateException.class,
        () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));
    assertThrows(
        IllegalStateException.class,
        () -> service.startRunOwnedInitialLaunch(request, launchEvidence(request)));

    assertEquals(1, store.size());
    assertEquals(
        RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(),
        store.get(10L).getRunOwnedStartRequestId());
    assertEquals("STARTING", store.get(10L).getStatus());
    verify(worldManagementClient, never())
        .activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
  }

  @Test
  void startSessionLeavesScriptPinTupleAbsentUntilOwnerPinTransition() {
    doReturn(
            ResolveLaunchDescriptorResponse.newBuilder()
                .setLaunchDescriptor(
                    net.firedevops.firemud.gamedesign.v1.LaunchDescriptor.newBuilder()
                        .setLaunchDescriptorId("ld-pinned")
                        .setTenantId("1")
                        .setGameTemplateId(3L)
                        .setControlPlaneRequestId("cp-pinned")
                        .setVersionId(11L)
                        .setScriptPatchVersion("patch-1")
                        .setRuntimeFlagsJson("{}")
                        .setGenerationConfigRevision("genrev-11")
                        .setVersionStateEpoch(77L)
                        .setReleaseBundleId(77L)
                        .setPublishedReleaseBundleRef(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF)
                        .build())
                .build())
        .when(gameDesignClient)
        .resolveLaunchDescriptor(any(Long.class), any(Long.class), any());

    GameInstanceDto dto = service.startSession(new StartSessionRequest(1L, 3L, "cp-pinned", 42L));

    assertNull(dto.scriptPatchVersion());
    assertNull(dto.scriptPinEpoch());
    assertNull(store.get(dto.id()).getScriptPinEpoch());
    ArgumentCaptor<String> scriptPatchVersion = ArgumentCaptor.forClass(String.class);
    verify(worldManagementClient)
        .prepareWorldInstance(
            eq(1L),
            eq(dto.id()),
            eq(3L),
            eq("cp-pinned"),
            eq("ld-pinned"),
            eq(11L),
            scriptPatchVersion.capture(),
            eq("{}"),
            eq("genrev-11"),
            eq(77L),
            eq(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF),
            eq(77L),
            org.mockito.ArgumentMatchers.isNull());
    assertNull(scriptPatchVersion.getValue());
  }

  @Test
  void startSessionDoesNotCompensateWhenStartedMetricFails() {
    MeterRegistry failingMeterRegistry = mock(MeterRegistry.class);
    when(failingMeterRegistry.counter("game_sessions_started_total"))
        .thenThrow(new IllegalStateException("metrics unavailable"));
    service =
        new GameInstanceServiceImpl(
            repository,
            mapper,
            stateService,
            gameDesignClient,
            null,
            worldManagementClient,
            null,
            null,
            failingMeterRegistry,
            immediateTransactionOperations());

    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-metric-failure", 42L);

    GameInstanceDto dto = service.startSession(request);

    assertEquals("RUNNING", dto.status());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(stateService, never()).deleteState(1L, 10L);
  }

  @Test
  void startSessionQuarantinesOwnerWhenWorldActivationFails() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-activation-failure", 42L);
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_ACTIVATION_FAILED")
                        .setMessage("activation failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(states.capture());
    assertEquals("STARTING", states.getValue().status());
    verify(stateService, never()).deleteState(1L, 10L);
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
    verify(repository, never()).deleteById(10L);
    assertEquals("STARTING", store.get(10L).getStatus());
  }

  @Test
  void startSessionQuarantinesOwnerAfterAmbiguousWorldActivationResponse() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-activation-timeout", 42L);
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenThrow(new IllegalStateException("activation response timed out"));

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    verify(stateService).saveState(any(GameInstanceDto.class));
    verify(stateService, never()).deleteState(1L, 10L);
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
    verify(repository, never()).deleteById(10L);
    assertEquals("STARTING", store.get(10L).getStatus());
  }

  @Test
  void startSessionQuarantinesOwnerWhenRuntimeStateSaveFailsAfterActivation() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-runtime-save-failure", 42L);
    AtomicInteger saveCount = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (saveCount.incrementAndGet() == 2) {
                throw new IllegalStateException("redis down");
              }
              return null;
            })
        .when(stateService)
        .saveState(any(GameInstanceDto.class));

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    verify(worldManagementClient).activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(3)).saveState(states.capture());
    assertEquals(
        List.of("STARTING", "RUNNING", "STARTING"),
        states.getAllValues().stream().map(GameInstanceDto::status).toList());
    verify(stateService, never()).deleteState(1L, 10L);
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
    verify(repository, never()).deleteById(10L);
    assertEquals("STARTING", store.get(10L).getStatus());
  }

  @Test
  void startSessionQuarantinesOwnerWhenLocalFinalizationFailsAfterActivation() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-finalization-failure", 42L);
    doThrow(new IllegalStateException("local finalization failed"))
        .when(mapper)
        .toDto(any(GameInstance.class));

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    verify(worldManagementClient).activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(3)).saveState(states.capture());
    assertEquals(
        List.of("STARTING", "RUNNING", "STARTING"),
        states.getAllValues().stream().map(GameInstanceDto::status).toList());
    verify(stateService, never()).deleteState(1L, 10L);
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
    verify(repository, never()).deleteById(10L);
    assertEquals("STARTING", store.get(10L).getStatus());
  }

  @Test
  void startSessionFailsWhenWorldPreparationFails() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-6", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_UNAVAILABLE")
                        .setMessage("world unavailable")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    verify(stateService, never()).saveState(any());
    assertEquals(0, store.size());
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
  }

  @Test
  void startSessionUsesPreparationAuthorityErrorWhenPreparationTransportFails() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-preparation-timeout", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenThrow(new IllegalStateException("preparation response timed out"));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals("world preparation authority unavailable", error.getMessage());
    assertEquals("preparation response timed out", error.getCause().getMessage());
    verify(stateService, never()).saveState(any());
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
  }

  @Test
  void startSessionPreservesStartFailureWhenPreparedWorldCleanupTransportFails() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-fail-prepared", 42L);
    doThrow(new IllegalStateException("state save failed")).when(stateService).saveState(any());
    when(worldManagementClient.failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any()))
        .thenThrow(new IllegalStateException("fail-prepared response timed out"));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals("state save failed", error.getMessage());
    verify(worldManagementClient)
        .failPreparedWorldInstance(
            eq(1L), eq(10L), eq(1L), eq("session start failed before admission opened"));
  }

  @Test
  void startSessionFailsClosedWhenWorldPreparationResponseIsNull() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-null-world", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(null);

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals("WORLD_AUTHORITY_MALFORMED: response was null", error.getMessage());
  }

  @Test
  void startSessionFailsClosedWhenWorldPreparationOmitsSnapshotAndError() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-empty-world", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse
                .getDefaultInstance());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals(
        "WORLD_AUTHORITY_MALFORMED: response omitted lifecycle snapshot", error.getMessage());
  }

  @Test
  void startSessionFailsClosedWhenWorldPreparationScopeDoesNotMatch() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-mismatched-world", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(worldPreparationSnapshot("2", "10", 1L));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals(
        "WORLD_AUTHORITY_SCOPE_MISMATCH: lifecycle response does not match the requested instance",
        error.getMessage());
  }

  @Test
  void startSessionFailsClosedWhenWorldPreparationEpochIsNotPositive() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-zero-world-epoch", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(worldPreparationSnapshot("1", "10", 0L));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals("WORLD_AUTHORITY_MALFORMED: lifecycle epoch must be positive", error.getMessage());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "not-a-number,10,tenantId",
    "1,not-a-number,gameInstanceId"
  })
  void startSessionPrefixesMalformedWorldIdentifiersAndRetainsCause(
      String tenantId, String gameInstanceId, String fieldName) {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-malformed-world-id", 42L);
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenReturn(worldPreparationSnapshot(tenantId, gameInstanceId, 1L));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals(
        "WORLD_AUTHORITY_MALFORMED: " + fieldName + " must be numeric", error.getMessage());
    assertEquals(fieldName + " must be numeric", error.getCause().getMessage());
  }

  @Test
  void startSessionFailsClosedWhenWorldPreparationStatusIsAlreadyActive() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-active-world", 42L);
    doReturn(
            net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId("1")
                        .setGameInstanceId("10")
                        .setLifecycleEpoch(1L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE)
                        .build())
                .build())
        .when(worldManagementClient)
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals(
        "WORLD_AUTHORITY_MALFORMED: lifecycle response has unexpected status", error.getMessage());
    verify(worldManagementClient, never())
        .activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
    verify(stateService, never()).saveState(any());
  }

  @ParameterizedTest
  @EnumSource(
      value = WorldInstanceLifecycleStatus.class,
      names = {
        "WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING",
        "WORLD_INSTANCE_LIFECYCLE_STATUS_FAILED_PRE_ACTIVATION"
      })
  void startSessionWithReplacementRejectsKnownNonActiveWorldLifecycle(
      WorldInstanceLifecycleStatus status) {
    StartSessionRequest request =
        new StartSessionRequest(2L, 3L, "cp-known-non-active-" + status.name(), 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.getWorldInstanceLifecycle(2L, 7L))
        .thenReturn(worldLifecycleSnapshot("2", "7", 3L, status));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals("WORLD_INSTANCE_LIFECYCLE_NOT_ACTIVE: instance is not ACTIVE", error.getMessage());
    assertEquals("RUNNING", store.get(7L).getStatus());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void startSessionFailsClosedWhenWorldActivationOmitsSnapshotAndError() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-empty-activation", 42L);
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .getDefaultInstance());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals(
        "WORLD_AUTHORITY_MALFORMED: response omitted lifecycle snapshot", error.getMessage());
  }

  @Test
  void stopSessionFailsClosedWhenWorldTerminationOmitsSnapshotAndError() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), any(), any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse
                .getDefaultInstance());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    assertEquals(
        "WORLD_AUTHORITY_MALFORMED: response omitted lifecycle snapshot", error.getMessage());
  }

  @Test
  void startSessionStopsExistingRunningSessionOnlyWithinTenantAndOwner() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-2", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));

    GameInstanceDto dto = service.startSession(request, true);

    verify(repository).findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING");
    verify(stateService, times(2)).saveState(any(GameInstanceDto.class));
    verify(stateService).deleteState(2L, 7L);
    verify(worldManagementClient).getWorldInstanceLifecycle(2L, 7L);
    verify(worldManagementClient)
        .terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), anyString(), eq("session replacement requested"));
    ArgumentCaptor<GameInstance> savedInstances = ArgumentCaptor.forClass(GameInstance.class);
    verify(repository, times(4)).save(savedInstances.capture());
    assertEquals(
        1,
        savedInstances.getAllValues().stream()
            .filter(instance -> Long.valueOf(7L).equals(instance.getId()))
            .filter(instance -> "STOPPED".equals(instance.getStatus()))
            .count());
    assertEquals("STOPPED", store.get(7L).getStatus());
    assertEquals("RUNNING", store.get(dto.id()).getStatus());
  }

  @Test
  void startSessionWithoutReplacementLeavesExistingSessionRunning() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-3", 42L);

    service.startSession(request, false);

    verify(repository, never()).findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING");
    verify(stateService, times(2)).saveState(any(GameInstanceDto.class));
  }

  @Test
  void ordinaryStartRequiresWorkloadTransportBeforeStaging() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-no-workload", 42L);
    doThrow(new IllegalStateException("WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE"))
        .when(worldManagementClient)
        .requireLifecycleTransport();

    assertEquals(
        "WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE",
        assertThrows(IllegalStateException.class, () -> service.startSession(request))
            .getMessage());
    assertTrue(store.isEmpty());
    verify(repository, never()).save(any());
    verifyNoInteractions(stateService);
  }

  @Test
  void ordinaryStopRequiresWorkloadTransportBeforeWithdrawingProjectionOrDispatch() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    doThrow(new IllegalStateException("WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE"))
        .when(worldManagementClient)
        .requireLifecycleTransport();

    assertEquals(
        "WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE",
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L)).getMessage());
    assertEquals("RUNNING", store.get(10L).getStatus());
    assertNull(store.get(10L).getStopRequestId());
    assertNull(store.get(10L).getStopExpectedActiveEpoch());
    verify(repository, never()).save(any());
    verifyNoInteractions(stateService);
    verify(worldManagementClient, never()).getWorldInstanceLifecycle(anyLong(), anyLong());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopSessionDeletesState() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");

    GameInstanceDto dto = service.stopSession(10L);

    var order = inOrder(stateService, worldManagementClient);
    order.verify(worldManagementClient).requireLifecycleTransport();
    order.verify(stateService).deleteState(1L, 10L);
    order.verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    order.verify(stateService).deleteState(1L, 10L);
    order
        .verify(worldManagementClient)
        .terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), anyString(), eq("session stop requested"));
    assertEquals("STOPPED", dto.status());
    assertEquals("STOPPED", store.get(10L).getStatus());
  }

  @Test
  void ordinaryStopRefusesFixtureBeforeAndAfterFirstAdmission() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(repository.hasPendingRunOwnedFixtureAdmission(1L, 10L)).thenReturn(true, false);
    when(repository.isRunOwnedFixtureAssociated(1L, 10L)).thenReturn(true);

    LifecycleOutcomeException pending =
        assertThrows(LifecycleOutcomeException.class, () -> service.stopSession(10L));

    assertEquals("SESSION_INITIAL_ADMISSION_PENDING", pending.code());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verifyNoInteractions(stateService);
    verify(worldManagementClient, never()).getWorldInstanceLifecycle(anyLong(), anyLong());
    assertNull(store.get(10L).getRunOwnedStartRequestId());
    assertNull(store.get(10L).getStopRequestId());

    LifecycleOutcomeException committed =
        assertThrows(LifecycleOutcomeException.class, () -> service.stopSession(10L));

    assertEquals("FIXTURE_DRAIN_REQUIRED", committed.code());
    assertEquals("RUNNING", store.get(10L).getStatus());
    assertNull(store.get(10L).getStopRequestId());
    verify(repository, never()).save(any());
    verifyNoInteractions(stateService, worldManagementClient);
  }

  @Test
  void ordinaryReplacementRefusesFixtureAfterFirstAdmission() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-2", 42L);
    GameInstance fixture = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(fixture));
    when(repository.isRunOwnedFixtureAssociated(2L, 7L)).thenReturn(true);

    LifecycleOutcomeException committed =
        assertThrows(LifecycleOutcomeException.class, () -> service.startSession(request, true));

    assertEquals("FIXTURE_DRAIN_REQUIRED", committed.code());
    assertEquals("RUNNING", store.get(7L).getStatus());
    verify(repository, never()).save(any());
    verifyNoInteractions(stateService);
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopSessionFinalizesLocallyWhenWorldIsAlreadyTerminated() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            worldLifecycleSnapshot(
                "1",
                "10",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));

    GameInstanceDto dto = service.stopSession(10L);

    assertEquals("STOPPED", dto.status());
    assertEquals("STOPPED", store.get(10L).getStatus());
    var order = inOrder(stateService, worldManagementClient);
    order.verify(stateService).deleteState(1L, 10L);
    order.verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    order.verify(stateService).deleteState(1L, 10L);
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopSessionMapsTerminationInProgressResponseToLifecycleOutcome() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), any(), any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    WorldInstanceLifecycleSnapshot.newBuilder()
                        .setTenantId("1")
                        .setGameInstanceId("10")
                        .setLifecycleEpoch(3L)
                        .setStatus(
                            WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATING)
                        .build())
                .build());

    LifecycleOutcomeException error =
        assertThrows(LifecycleOutcomeException.class, () -> service.stopSession(10L));

    assertEquals("WORLD_TERMINATION_IN_PROGRESS", error.code());
    assertEquals("session termination is already in progress", error.detailMessage());
    assertEquals("STOPPING", store.get(10L).getStatus());
  }

  @Test
  void stopSessionKeepsSessionStoppedWhenFinalizationFailsAfterWorldTermination() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    AtomicInteger mapperCalls = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (mapperCalls.getAndIncrement() == 0) {
                throw new IllegalStateException("local finalization failed");
              }
              return configureMappedDto(invocation.getArgument(0));
            })
        .when(mapper)
        .toDto(any(GameInstance.class));

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    verify(worldManagementClient)
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), any(), any());
    verify(mapper, times(2)).toDto(any(GameInstance.class));
    assertEquals("STOPPED", store.get(10L).getStatus());
  }

  @Test
  void startSessionFailsFastWhenStateSaveFails() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-4", 42L);
    doThrow(new IllegalStateException("redis down")).when(stateService).saveState(any());

    assertThrows(IllegalStateException.class, () -> service.startSession(request));

    verify(stateService).saveState(any());
    verify(stateService, never()).deleteState(1L, 10L);
    assertEquals(0, store.size());
  }

  @Test
  void startSessionWithReplacementRestoresExistingRunningStateWhenNewStateSaveFails() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-5", 42L);
    GameInstance existing =
        persistExisting(7L, 2L, "v1", "patch-1", 42L, "RUNNING", 100L, 3L, "pin-request-1");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    AtomicInteger saveCount = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (saveCount.incrementAndGet() == 1) {
                throw new IllegalStateException("redis down");
              }
              return null;
            })
        .when(stateService)
        .saveState(any());

    assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals(1, store.size());
    assertEquals("RUNNING", store.get(7L).getStatus());
    assertEquals("patch-1", store.get(7L).getScriptPatchVersion());
    assertEquals(100L, store.get(7L).getScriptPatchBaseVersionId());
    assertEquals(3L, store.get(7L).getScriptPinEpoch());
    assertEquals("pin-request-1", store.get(7L).getScriptPatchPinnedControlPlaneRequestId());
    verify(stateService, never()).deleteState(2L, 7L);
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(2)).saveState(states.capture());
    assertEquals(10L, states.getAllValues().get(0).id());
    assertEquals(7L, states.getAllValues().get(1).id());
    assertEquals("RUNNING", states.getAllValues().get(1).status());
    assertEquals(100L, states.getAllValues().get(1).scriptPatchBaseVersionId());
    verify(worldManagementClient, never()).getWorldInstanceLifecycle(anyLong(), anyLong());
  }

  @Test
  void startSessionWithReplacementLeavesExistingSessionStoppingWhenTerminationFails() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-5", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), any(), any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("ENTITY_CLEANUP_FAILED")
                        .setMessage("cleanup failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals(1, store.size());
    assertEquals("STOPPING", store.get(7L).getStatus());
    verify(stateService).deleteState(2L, 7L);
    verify(stateService).deleteState(2L, 10L);
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(1)).saveState(states.capture());
    assertEquals(10L, states.getValue().id());
  }

  @Test
  void startSessionWithReplacementFinalizesAlreadyTerminatedExistingSession() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-terminated-replacement", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.getWorldInstanceLifecycle(2L, 7L))
        .thenReturn(
            worldLifecycleSnapshot(
                "2",
                "7",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));

    GameInstanceDto dto = service.startSession(request, true);

    assertEquals("STOPPED", store.get(7L).getStatus());
    assertEquals("RUNNING", dto.status());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void startSessionWithReplacementDoesNotRestoreAlreadyTerminatedExistingSessionOnFailure() {
    StartSessionRequest request =
        new StartSessionRequest(2L, 3L, "cp-terminated-replacement-failure", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.getWorldInstanceLifecycle(2L, 7L))
        .thenReturn(
            worldLifecycleSnapshot(
                "2",
                "7",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_ACTIVATION_FAILED")
                        .setMessage("activation failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals("STOPPED", store.get(7L).getStatus());
    verify(stateService).deleteState(2L, 7L);
    verify(stateService, never()).saveState(argThat(state -> state.id() == 7L));
  }

  @Test
  void startSessionWithReplacementLeavesExistingSessionStoppingWhenTerminationIsInProgress() {
    StartSessionRequest request =
        new StartSessionRequest(2L, 3L, "cp-terminating-replacement", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.getWorldInstanceLifecycle(2L, 7L))
        .thenReturn(
            worldLifecycleSnapshot(
                "2",
                "7",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATING));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals(
        "WORLD_TERMINATION_IN_PROGRESS: replaced session is already terminating",
        error.getMessage());
    assertEquals("STOPPING", store.get(7L).getStatus());
    assertEquals(1, store.size());
    verify(stateService).deleteState(2L, 10L);
    verify(stateService, never()).saveState(argThat(state -> state.id() == 7L));
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void startSessionWithReplacementRestoresExistingStateWhenWorldLifecyclePreflightFails() {
    StartSessionRequest request =
        new StartSessionRequest(2L, 3L, "cp-world-preflight-failure", 42L);
    GameInstance existing = persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(2L, 42L, "RUNNING"))
        .thenReturn(Optional.of(existing));
    when(worldManagementClient.getWorldInstanceLifecycle(2L, 7L))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_LIFECYCLE_UNAVAILABLE")
                        .setMessage("lifecycle read failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals(1, store.size());
    assertEquals("RUNNING", store.get(7L).getStatus());
    verify(stateService).deleteState(2L, 7L);
    verify(stateService).deleteState(2L, 10L);
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService, times(2)).saveState(states.capture());
    assertEquals(10L, states.getAllValues().get(0).id());
    assertEquals(7L, states.getAllValues().get(1).id());
    assertEquals("RUNNING", states.getAllValues().get(1).status());
    verify(worldManagementClient).getWorldInstanceLifecycle(2L, 7L);
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
    verify(worldManagementClient)
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), anyString());
    verify(repository).deleteById(10L);
  }

  @Test
  void startSessionDoesNotResurrectReplacedSessionWhenActivationFails() {
    StartSessionRequest request = new StartSessionRequest(2L, 3L, "cp-activation-failure", 42L);
    persistExisting(7L, 2L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_ACTIVATION_FAILED")
                        .setMessage("activation failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.startSession(request, true));

    assertEquals("STOPPED", store.get(7L).getStatus());
    assertEquals("STARTING", store.get(10L).getStatus());
    verify(stateService).deleteState(2L, 7L);
    verify(stateService, times(1)).saveState(any(GameInstanceDto.class));
    verify(worldManagementClient, never())
        .failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any());
    verify(repository, never()).deleteById(10L);
  }

  @Test
  void restartOfAlreadyStoppedSessionStillRestoresRunningState() {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPED");

    service.restartSession(10L);

    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(repository).findByTenantIdAndGameInstanceIdForUpdate(1L, 10L);
    ArgumentCaptor<GameInstanceDto> restored = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(restored.capture());
    assertEquals("RUNNING", restored.getValue().status());
  }

  @Test
  void stopRetryFinalizesRetainedStoppingAfterWorldConfirmedTermination() {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            worldLifecycleSnapshot(
                "1",
                "10",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));

    service.stopSession(10L);

    assertEquals("STOPPED", store.get(10L).getStatus());
    verify(stateService).deleteState(1L, 10L);
    verify(stateService, never()).saveState(any(GameInstanceDto.class));
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retainedStopCanFinalizeWithoutMutationTransportOnlyAfterTerminalRead(boolean dispatched) {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    UUID requestId = UUID.randomUUID();
    store.get(10L).setStopRequestId(requestId);
    if (dispatched) {
      store.get(10L).setStopExpectedActiveEpoch(2L);
    }
    doThrow(new IllegalStateException("WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE"))
        .when(worldManagementClient)
        .requireLifecycleTransport();
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            worldLifecycleSnapshot(
                "1",
                "10",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));

    assertEquals("STOPPED", service.stopSession(10L).status());
    assertEquals("STOPPED", store.get(10L).getStatus());
    assertNull(store.get(10L).getStopRequestId());
    assertNull(store.get(10L).getStopExpectedActiveEpoch());
    var order = inOrder(worldManagementClient, stateService);
    order.verify(worldManagementClient).requireLifecycleTransport();
    order.verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    if (!dispatched) {
      order.verify(stateService).deleteState(1L, 10L);
    } else {
      verifyNoInteractions(stateService);
    }
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @ParameterizedTest
  @EnumSource(
      value = WorldInstanceLifecycleStatus.class,
      names = {
        "WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE",
        "WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATING"
      })
  void retainedStopWithoutMutationTransportCannotWithdrawOrDispatch(
      WorldInstanceLifecycleStatus status) {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    UUID requestId = UUID.randomUUID();
    store.get(10L).setStopRequestId(requestId);
    doThrow(new IllegalStateException("WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE"))
        .when(worldManagementClient)
        .requireLifecycleTransport();
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(worldLifecycleSnapshot("1", "10", 2L, status));

    assertEquals(
        "WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE",
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L)).getMessage());
    assertEquals("STOPPING", store.get(10L).getStatus());
    assertEquals(requestId, store.get(10L).getStopRequestId());
    assertNull(store.get(10L).getStopExpectedActiveEpoch());
    verifyNoInteractions(stateService);
    verify(repository, never()).save(any());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void retainedStopWithoutMutationTransportRefusesTerminalReadForAnotherInstance() {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    UUID requestId = UUID.randomUUID();
    store.get(10L).setStopRequestId(requestId);
    doThrow(new IllegalStateException("WORLD_LIFECYCLE_WORKLOAD_TRANSPORT_UNAVAILABLE"))
        .when(worldManagementClient)
        .requireLifecycleTransport();
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            worldLifecycleSnapshot(
                "1",
                "11",
                3L,
                WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED));

    assertTrue(
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L))
            .getMessage()
            .contains("WORLD_AUTHORITY_SCOPE_MISMATCH"));
    assertEquals("STOPPING", store.get(10L).getStatus());
    assertEquals(requestId, store.get(10L).getStopRequestId());
    verifyNoInteractions(stateService);
    verify(repository, never()).save(any());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopRetryDispatchesAnOrdinaryStopInterruptedBeforeWorldWasCalled() {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    UUID requestId = UUID.randomUUID();
    store.get(10L).setStopRequestId(requestId);

    assertEquals("STOPPED", service.stopSession(10L).status());

    verify(stateService, times(2)).deleteState(1L, 10L);
    verify(worldManagementClient)
        .terminateWorldInstance(1L, 10L, 2L, "session-stop-" + requestId, "session stop requested");
    assertNull(store.get(10L).getStopRequestId());
    assertNull(store.get(10L).getStopExpectedActiveEpoch());
  }

  @Test
  void stopRetryPreservesTheSameWorldRequestAfterDispatchBecameUncertain() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.terminateWorldInstance(
            eq(1L), eq(10L), eq(2L), anyString(), anyString()))
        .thenThrow(new IllegalStateException("transport interrupted"))
        .thenReturn(
            TerminateWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    WorldInstanceLifecycleSnapshot.newBuilder()
                        .setTenantId("1")
                        .setGameInstanceId("10")
                        .setLifecycleEpoch(3L)
                        .setStatus(
                            WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED))
                .build());

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));
    UUID requestId = store.get(10L).getStopRequestId();
    assertNotNull(requestId);
    assertEquals(2L, store.get(10L).getStopExpectedActiveEpoch());

    assertEquals("STOPPED", service.stopSession(10L).status());
    verify(stateService, times(2)).deleteState(1L, 10L);
    verify(worldManagementClient, times(2))
        .terminateWorldInstance(1L, 10L, 2L, "session-stop-" + requestId, "session stop requested");
  }

  @Test
  void retainedPredecessorStoppingDoesNotCreateANewWorldRequest() {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");

    LifecycleOutcomeException pending =
        assertThrows(LifecycleOutcomeException.class, () -> service.stopSession(10L));

    assertEquals("WORLD_TERMINATION_IN_PROGRESS", pending.code());
    assertEquals("STOPPING", store.get(10L).getStatus());
    assertNull(store.get(10L).getStopRequestId());
    verifyNoInteractions(stateService);
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopSessionFailsFastWhenStateDeleteFails() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    doThrow(new IllegalStateException("redis down")).when(stateService).deleteState(1L, 10L);

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    verify(stateService).deleteState(1L, 10L);
    verify(worldManagementClient, never()).getWorldInstanceLifecycle(anyLong(), anyLong());
    verify(stateService).saveState(any(GameInstanceDto.class));
    assertEquals("RUNNING", store.get(10L).getStatus());
  }

  @Test
  void stopSessionLeavesStoppingStateWhenWorldTerminationFailsAfterRequest() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), any(), any()))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("ENTITY_CLEANUP_FAILED")
                        .setMessage("cleanup failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    verify(stateService, times(2)).deleteState(1L, 10L);
    verify(stateService, never()).saveState(any(GameInstanceDto.class));
    assertEquals("STOPPING", store.get(10L).getStatus());
  }

  @Test
  void stopSessionRestoresExistingStateWhenWorldLifecyclePreflightFails() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse.newBuilder()
                .setError(
                    net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                        .setCode("WORLD_LIFECYCLE_UNAVAILABLE")
                        .setMessage("lifecycle read failed")
                        .build())
                .build());

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(stateService).deleteState(1L, 10L);
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(states.capture());
    assertEquals(10L, states.getValue().id());
    assertEquals("RUNNING", states.getValue().status());
    verify(worldManagementClient).getWorldInstanceLifecycle(1L, 10L);
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopCompensationRetainsTheCurrentScriptPinInSqlAndProjection() {
    persistExisting(10L, 1L, "v1", "old-patch", 42L, "RUNNING", 100L, 7L, "old-pin");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenAnswer(invocation -> {
          var current = store.get(10L);
          current.setScriptPatchVersion("new-patch");
          current.setScriptPinEpoch(8L);
          current.setScriptPatchPinnedControlPlaneRequestId("new-pin");
          return net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse
              .newBuilder()
              .setError(
                  net.firedevops.firemud.shared.v1.ErrorDetail.newBuilder()
                      .setCode("WORLD_LIFECYCLE_UNAVAILABLE")
                      .setMessage("lifecycle read failed"))
              .build();
        });

    assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    var restored = store.get(10L);
    assertEquals("RUNNING", restored.getStatus());
    assertEquals("new-patch", restored.getScriptPatchVersion());
    assertEquals(8L, restored.getScriptPinEpoch());
    assertEquals("new-pin", restored.getScriptPatchPinnedControlPlaneRequestId());
    ArgumentCaptor<GameInstanceDto> states = ArgumentCaptor.forClass(GameInstanceDto.class);
    verify(stateService).saveState(states.capture());
    assertEquals("RUNNING", states.getValue().status());
    assertEquals("new-patch", states.getValue().scriptPatchVersion());
    assertEquals(8L, states.getValue().scriptPinEpoch());
    assertEquals("new-pin", states.getValue().scriptPinControlPlaneRequestId());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void stopSessionUsesLifecycleAuthorityConstantWhenLifecycleReadTransportFails() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenThrow(new IllegalStateException("lifecycle read timed out"));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    assertEquals("world lifecycle authority unavailable", error.getMessage());
    assertEquals("lifecycle read timed out", error.getCause().getMessage());
    assertEquals("RUNNING", store.get(10L).getStatus());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stopRereadsOnlyTheSameRetainedRequestWhenWorldIsTerminating(boolean sameRequest) {
    persistExisting(10L, 1L, "v1", null, 42L, "STOPPING");
    UUID requestId = UUID.randomUUID();
    store.get(10L).setStopRequestId(requestId);
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenAnswer(invocation -> {
          // Model a durable update between the initial snapshot and the World response.
          store.get(10L).setStopExpectedActiveEpoch(7L);
          if (!sameRequest) {
            store.get(10L).setStopRequestId(UUID.randomUUID());
          }
          return GetWorldInstanceLifecycleResponse.newBuilder()
              .setWorldInstance(
                  WorldInstanceLifecycleSnapshot.newBuilder()
                      .setTenantId("1")
                      .setGameInstanceId("10")
                      .setLifecycleEpoch(8L)
                      .setStatus(
                          WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATING))
              .build();
        });

    if (sameRequest) {
      when(worldManagementClient.terminateWorldInstance(
              1L, 10L, 7L, "session-stop-" + requestId, "session stop requested"))
          .thenReturn(
              TerminateWorldInstanceResponse.newBuilder()
                  .setWorldInstance(
                      WorldInstanceLifecycleSnapshot.newBuilder()
                          .setTenantId("1")
                          .setGameInstanceId("10")
                          .setLifecycleEpoch(9L)
                          .setStatus(
                              WorldInstanceLifecycleStatus
                                  .WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED))
                  .build());
      assertEquals("STOPPED", service.stopSession(10L).status());
      verify(worldManagementClient)
          .terminateWorldInstance(
              1L, 10L, 7L, "session-stop-" + requestId, "session stop requested");
    } else {
      LifecycleOutcomeException changed =
          assertThrows(LifecycleOutcomeException.class, () -> service.stopSession(10L));
      assertEquals("SESSION_STOP_CHANGED", changed.code());
      verify(worldManagementClient, never())
          .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
    }
  }

  @Test
  void stopSessionLeavesStoppingStateWhenWorldTerminationIsInProgress() {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(
            net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId("1")
                        .setGameInstanceId("10")
                        .setLifecycleEpoch(2L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATING)
                        .build())
                .build());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    assertEquals(
        "WORLD_TERMINATION_IN_PROGRESS: session termination is already in progress",
        error.getMessage());
    assertEquals("STOPPING", store.get(10L).getStatus());
    verify(stateService).deleteState(1L, 10L);
    verify(stateService, never()).saveState(any(GameInstanceDto.class));
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  @ParameterizedTest
  @EnumSource(
      value = WorldInstanceLifecycleStatus.class,
      names = {
        "WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING",
        "WORLD_INSTANCE_LIFECYCLE_STATUS_FAILED_PRE_ACTIVATION"
      })
  void stopSessionRejectsKnownNonActiveWorldLifecycle(WorldInstanceLifecycleStatus status) {
    persistExisting(10L, 1L, "v1", null, 42L, "RUNNING");
    when(worldManagementClient.getWorldInstanceLifecycle(1L, 10L))
        .thenReturn(worldLifecycleSnapshot("1", "10", 3L, status));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.stopSession(10L));

    assertEquals("WORLD_INSTANCE_LIFECYCLE_NOT_ACTIVE: instance is not ACTIVE", error.getMessage());
    assertEquals("RUNNING", store.get(10L).getStatus());
    verify(worldManagementClient, never())
        .terminateWorldInstance(anyLong(), anyLong(), anyLong(), anyString(), anyString());
  }

  private void configureRepositoryPersistence() {
    when(repository.save(any(GameInstance.class)))
        .thenAnswer(invocation -> {
          GameInstance input = invocation.getArgument(0);
          if (input.getId() == null) {
            input.setId(nextId.getAndIncrement());
          }
          store.put(input.getId(), copyOf(input));
          return input;
        });
    when(repository.findById(any(Long.class)))
        .thenAnswer(invocation -> {
          Long id = invocation.getArgument(0);
          GameInstance stored = store.get(id);
          return stored == null ? Optional.empty() : Optional.of(copyOf(stored));
        });
    when(repository.findByTenantIdAndRunOwnedStartRequestIdForUpdate(anyLong(), anyString()))
        .thenAnswer(invocation -> {
          Long tenantId = invocation.getArgument(0);
          String requestId = invocation.getArgument(1);
          return store.values().stream()
              .filter(instance -> tenantId.equals(instance.getTenantId()))
              .filter(instance -> requestId.equals(instance.getRunOwnedStartRequestId()))
              .findFirst()
              .map(GameInstanceServiceImplTest::copyOf);
        });
    when(repository.findByTenantIdAndGameInstanceIdForUpdate(anyLong(), anyLong()))
        .thenAnswer(invocation -> {
          Long tenantId = invocation.getArgument(0);
          Long gameInstanceId = invocation.getArgument(1);
          GameInstance stored = store.get(gameInstanceId);
          return stored != null && tenantId.equals(stored.getTenantId())
              ? Optional.of(copyOf(stored))
              : Optional.empty();
        });
    when(repository.findFirstByTenantIdAndOwnerAccountIdAndStatus(
            any(Long.class), any(Long.class), any()))
        .thenAnswer(invocation -> {
          Long tenantId = invocation.getArgument(0);
          Long ownerAccountId = invocation.getArgument(1);
          String status = invocation.getArgument(2);
          return store.values().stream()
              .filter(instance -> tenantId.equals(instance.getTenantId()))
              .filter(instance -> ownerAccountId.equals(instance.getOwnerAccountId()))
              .filter(instance -> status.equals(instance.getStatus()))
              .findFirst()
              .map(GameInstanceServiceImplTest::copyOf);
        });
    org.mockito.Mockito.doAnswer(
            invocation -> {
              Long id = invocation.getArgument(0);
              store.remove(id);
              return null;
            })
        .when(repository)
        .deleteById(any(Long.class));
  }

  private void configureMapper() {
    when(mapper.toDto(any(GameInstance.class)))
        .thenAnswer(invocation -> configureMappedDto(invocation.getArgument(0)));
  }

  private GameInstanceDto configureMappedDto(GameInstance entity) {
    return new GameInstanceDto(
        entity.getId(),
        entity.getTenantId(),
        entity.getRuntimeVersion(),
        entity.getScriptPatchVersion(),
        entity.getScriptPatchBaseVersionId(),
        entity.getScriptPinEpoch(),
        entity.getScriptPatchPinnedControlPlaneRequestId(),
        entity.getGameTemplateId(),
        entity.getLaunchDescriptorId(),
        entity.getVersionId(),
        entity.getReleaseBundleId(),
        entity.getVersionStateEpoch(),
        entity.getGenerationConfigRevision(),
        entity.getRemapSetId(),
        entity.getOwnerAccountId(),
        entity.getStatus());
  }

  private void configureLaunchPreflight() {
    when(gameDesignClient.resolveLaunchDescriptor(any(Long.class), any(Long.class), any()))
        .thenAnswer(invocation ->
            ResolveLaunchDescriptorResponse.newBuilder()
                .setLaunchDescriptor(
                    net.firedevops.firemud.gamedesign.v1.LaunchDescriptor.newBuilder()
                        .setLaunchDescriptorId("ld-" + invocation.getArgument(2, String.class))
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameTemplateId(invocation.getArgument(1, Long.class))
                        .setControlPlaneRequestId(invocation.getArgument(2, String.class))
                        .setVersionId(11L)
                        .setRuntimeFlagsJson("{}")
                        .setGenerationConfigRevision("genrev-11")
                        .setVersionStateEpoch(77L)
                        .setReleaseBundleId(77L)
                        .setPublishedReleaseBundleRef(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF)
                        .build())
                .build());
    when(gameDesignClient.resolveLaunchDescriptor(
            any(Long.class), any(Long.class), anyString(), any(AuthoredWorldSourceEvidence.class)))
        .thenAnswer(invocation -> {
          long tenantId = invocation.getArgument(0, Long.class);
          long gameTemplateId = invocation.getArgument(1, Long.class);
          String controlPlaneRequestId = invocation.getArgument(2, String.class);
          AuthoredWorldSourceEvidence sourceEvidence = invocation.getArgument(3);
          LaunchDescriptor descriptor = runOwnedDescriptorOverride;
          if (descriptor == null) {
            descriptor =
                RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
                        new StartSessionRequest(
                            tenantId, gameTemplateId, controlPlaneRequestId, 42L),
                        sourceEvidence,
                        runOwnedBundleRef(tenantId))
                    .launchDescriptor();
          }
          return ResolveLaunchDescriptorResponse.newBuilder()
              .setLaunchDescriptor(descriptor)
              .build();
        });
    when(gameDesignClient.getPublishedReleaseBundle(any(Long.class), any(Long.class)))
        .thenReturn(
            GetPublishedReleaseBundleResponse.newBuilder()
                .setBundle(publishedReleaseBundle(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF))
                .build());
    when(gameDesignClient.getVersionAssetArtifactState(any(Long.class), any(Long.class)))
        .thenReturn(
            GetVersionAssetArtifactStateResponse.newBuilder()
                .setArtifactState(
                    net.firedevops.firemud.gamedesign.v1.VersionAssetArtifactState.newBuilder()
                        .setTenantId("1")
                        .setVersionId(11L)
                        .setArtifactState(
                            net.firedevops.firemud.gamedesign.v1.ArtifactState
                                .ARTIFACT_STATE_PUBLISHED)
                        .setStateEpoch(2L)
                        .setManifestHash("manifest-11")
                        .addExportedManifestAssetKeys("manifest.json")
                        .build())
                .build());
    when(gameDesignClient.getVersionState(any(Long.class), any(Long.class)))
        .thenReturn(
            net.firedevops.firemud.gamedesign.v1.GetVersionStateResponse.newBuilder()
                .setVersionState(
                    net.firedevops.firemud.gamedesign.v1.VersionStateSnapshot.newBuilder()
                        .setTenantId("1")
                        .setVersionId(11L)
                        .setVersionState(
                            net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                                .VERSION_LIFECYCLE_STATE_PUBLISHED)
                        .setVersionStateEpoch(77L)
                        .setUpdatedAt("2026-04-15T10:00:00")
                        .build())
                .build());
  }

  private void assertNumericLaunchDeniedWithoutMutation(StartSessionRequest request) {
    Map<Long, GameInstance> before = new HashMap<>();
    store.forEach((id, instance) -> before.put(id, copyOf(instance)));

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals(
        "AUTHORED_WORLD_LAUNCH_BINDING_REQUIRED: Canonical authored-world source binding is"
            + " required to resolve a launch descriptor",
        error.getMessage());
    org.assertj.core.api.Assertions.assertThat(store).usingRecursiveComparison().isEqualTo(before);
    verify(gameDesignClient)
        .resolveLaunchDescriptor(
            request.tenantId(), request.gameTemplateId(), request.controlPlaneRequestId());
    verifyNoMoreInteractions(gameDesignClient);
    verifyNoInteractions(repository, worldManagementClient, stateService);
  }

  private static AuthoredWorldSourceEvidence sourceEvidence(StartSessionRequest request) {
    return sourceEvidence(request, 29L);
  }

  private static PublishedReleaseBundle publishedReleaseBundle(String publishedReleaseBundleRef) {
    return PublishedReleaseBundle.newBuilder()
        .setId(77L)
        .setVersionId(11L)
        .setAttestationSchemaVersion("v1")
        .setManifestHash("manifest-11")
        .addRequiredManifestAssetKeys("manifest.json")
        .setGenerationConfigRevision("genrev-11")
        .setPublishedReleaseBundleRef(publishedReleaseBundleRef)
        .build();
  }

  private static AuthoredWorldSourceEvidence sourceEvidence(
      StartSessionRequest request, long sourceGameRowId) {
    return sourceEvidence(request, sourceGameRowId, sourceOperationId(request));
  }

  private static AuthoredWorldSourceEvidence sourceEvidence(
      StartSessionRequest request, long sourceGameRowId, UUID operationId) {
    String targetNamespace = "dev";
    UUID registrationRequestId = UUID.fromString(request.controlPlaneRequestId());
    UUID canonicalTenantId = UUID.fromString("9db3ab6f-cc09-49d2-8f93-84484397a120");
    String tenantSlug = "fixture-tenant";
    String worldSlug = "demo";
    String worldDisplayName = "Demo World";
    String sourceGameTenantKey = Long.toString(request.tenantId());
    String provenanceKind = "NEW_GAME_ROW";
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            targetNamespace,
            registrationRequestId,
            canonicalTenantId,
            tenantSlug,
            worldSlug,
            worldDisplayName);
    return new AuthoredWorldSourceEvidence(
        1,
        targetNamespace,
        registrationRequestId,
        operationId,
        requestDigest,
        canonicalTenantId,
        tenantSlug,
        worldSlug,
        worldDisplayName,
        sourceGameRowId,
        sourceGameTenantKey,
        provenanceKind,
        AuthoredWorldSourceDigest.evidenceDigest(
            targetNamespace,
            registrationRequestId,
            operationId,
            requestDigest,
            canonicalTenantId,
            tenantSlug,
            worldSlug,
            worldDisplayName,
            sourceGameRowId,
            sourceGameTenantKey,
            provenanceKind));
  }

  private static net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence
      launchEvidence(StartSessionRequest request) {
    return launchEvidence(request, sourceEvidence(request));
  }

  private static net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence
      launchEvidence(StartSessionRequest request, AuthoredWorldSourceEvidence sourceEvidence) {
    return RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(request, sourceEvidence);
  }

  private String runOwnedBundleRef(long tenantId) {
    return runOwnedBundleRefOverride == null
        ? "prb:" + tenantId + ":11:77"
        : runOwnedBundleRefOverride;
  }

  private static UUID sourceOperationId(StartSessionRequest request) {
    return UUID.nameUUIDFromBytes(
        ("game-design-source-operation:" + request.controlPlaneRequestId())
            .getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void startSessionFailsWhenPublishedAssetProofDoesNotMatchReleaseBundle() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-proof", 42L);
    when(gameDesignClient.getVersionAssetArtifactState(any(Long.class), any(Long.class)))
        .thenReturn(
            GetVersionAssetArtifactStateResponse.newBuilder()
                .setArtifactState(
                    net.firedevops.firemud.gamedesign.v1.VersionAssetArtifactState.newBuilder()
                        .setTenantId("1")
                        .setVersionId(11L)
                        .setArtifactState(
                            net.firedevops.firemud.gamedesign.v1.ArtifactState
                                .ARTIFACT_STATE_PUBLISHED)
                        .setStateEpoch(2L)
                        .setManifestHash("different-manifest")
                        .addExportedManifestAssetKeys("manifest.json")
                        .build())
                .build());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals(
        "RELEASE_ATTESTATION_MISMATCH: published asset artifact state does not match the release"
            + " bundle",
        error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "another-owner-reference", "prb:1:11:77"})
  void startSessionRejectsPublishedBundleReferenceThatDoesNotMatchDescriptor(String bundleRef) {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-bundle-ref-mismatch", 42L);
    when(gameDesignClient.getPublishedReleaseBundle(1L, 11L))
        .thenReturn(
            GetPublishedReleaseBundleResponse.newBuilder()
                .setBundle(publishedReleaseBundle(bundleRef))
                .build());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals(
        "RELEASE_ATTESTATION_MISMATCH: resolved launch descriptor does not match the published"
            + " release bundle",
        error.getMessage());
    verify(worldManagementClient, never())
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
  }

  @Test
  void startSessionRejectsNonPositiveLaunchDescriptorTenantIdBeforeWorldPreparation() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-launch-tenant", 42L);
    doReturn(
            ResolveLaunchDescriptorResponse.newBuilder()
                .setLaunchDescriptor(
                    net.firedevops.firemud.gamedesign.v1.LaunchDescriptor.newBuilder()
                        .setLaunchDescriptorId("ld-cp-launch-tenant")
                        .setTenantId("0")
                        .setGameTemplateId(3L)
                        .setControlPlaneRequestId("cp-launch-tenant")
                        .setVersionId(11L)
                        .setRuntimeFlagsJson("{}")
                        .setGenerationConfigRevision("genrev-11")
                        .setVersionStateEpoch(77L)
                        .setReleaseBundleId(77L)
                        .setPublishedReleaseBundleRef(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF)
                        .build())
                .build())
        .when(gameDesignClient)
        .resolveLaunchDescriptor(anyLong(), anyLong(), anyString());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals("tenantId must be positive", error.getMessage());
    verify(worldManagementClient, never())
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());
    verify(stateService, never()).saveState(any());
  }

  @Test
  void startSessionFailsWhenReleaseBundleSchemaIsUnsupported() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-schema", 42L);
    when(gameDesignClient.getPublishedReleaseBundle(any(Long.class), any(Long.class)))
        .thenReturn(
            GetPublishedReleaseBundleResponse.newBuilder()
                .setBundle(
                    net.firedevops.firemud.gamedesign.v1.PublishedReleaseBundle.newBuilder()
                        .setId(77L)
                        .setVersionId(11L)
                        .setAttestationSchemaVersion("v999")
                        .setManifestHash("manifest-11")
                        .addRequiredManifestAssetKeys("manifest.json")
                        .setGenerationConfigRevision("genrev-11")
                        .build())
                .build());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.startSession(request));

    assertEquals(
        "SCHEMA_VERSION_UNSUPPORTED: unsupported published release bundle attestation schema v999",
        error.getMessage());
  }

  @Test
  void startSessionRejectsMalformedPreparedWorldInstanceGameInstanceIdBeforeActivation() {
    StartSessionRequest request = new StartSessionRequest(1L, 3L, "cp-prep-id", 42L);
    doReturn(
            net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId("1")
                        .setGameInstanceId("bad")
                        .setLifecycleEpoch(1L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING)
                        .build())
                .build())
        .when(worldManagementClient)
        .prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any());

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.startSession(request));

    assertEquals("WORLD_AUTHORITY_MALFORMED: gameInstanceId must be numeric", error.getMessage());
    assertEquals("gameInstanceId must be numeric", error.getCause().getMessage());
    verify(worldManagementClient, never())
        .activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
    verify(stateService, never()).saveState(any());
  }

  @Test
  void persistExistingPreservesScriptPinOwnerRequestIdInCopiedTuple() {
    GameInstance existing =
        persistExisting(7L, 2L, "v1", "patch-1", 42L, "RUNNING", 100L, 3L, "pin-request-1");

    assertEquals(100L, existing.getScriptPatchBaseVersionId());
    assertEquals(3L, existing.getScriptPinEpoch());
    assertEquals("pin-request-1", existing.getScriptPatchPinnedControlPlaneRequestId());
    assertEquals(100L, store.get(7L).getScriptPatchBaseVersionId());
    assertEquals("pin-request-1", store.get(7L).getScriptPatchPinnedControlPlaneRequestId());
  }

  private static net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse
      worldPreparationSnapshot(String tenantId, String gameInstanceId, long lifecycleEpoch) {
    return net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
        .setWorldInstance(
            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot.newBuilder()
                .setTenantId(tenantId)
                .setGameInstanceId(gameInstanceId)
                .setLifecycleEpoch(lifecycleEpoch)
                .setStatus(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                        .WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING)
                .build())
        .build();
  }

  private static GetWorldInstanceLifecycleResponse worldLifecycleSnapshot(
      String tenantId,
      String gameInstanceId,
      long lifecycleEpoch,
      WorldInstanceLifecycleStatus status) {
    return GetWorldInstanceLifecycleResponse.newBuilder()
        .setWorldInstance(
            WorldInstanceLifecycleSnapshot.newBuilder()
                .setTenantId(tenantId)
                .setGameInstanceId(gameInstanceId)
                .setLifecycleEpoch(lifecycleEpoch)
                .setStatus(status)
                .build())
        .build();
  }

  private void configureWorldActivation() {
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameInstanceId(Long.toString(invocation.getArgument(1, Long.class)))
                        .setGameTemplateId("3")
                        .setControlPlaneRequestId("cp")
                        .setLaunchDescriptorId("ld-cp")
                        .setVersionId("11")
                        .setReleaseBundleId("77")
                        .setGenerationConfigRevision("genrev-11")
                        .setPublishedReleaseBundleRef(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF)
                        .setVersionStateEpoch(77L)
                        .setLifecycleEpoch(1L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING)
                        .build())
                .build());
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
                .newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameInstanceId(Long.toString(invocation.getArgument(1, Long.class)))
                        .setGameTemplateId("3")
                        .setControlPlaneRequestId("cp")
                        .setLaunchDescriptorId("ld-cp")
                        .setVersionId("11")
                        .setReleaseBundleId("77")
                        .setGenerationConfigRevision("genrev-11")
                        .setPublishedReleaseBundleRef(OPAQUE_PUBLISHED_RELEASE_BUNDLE_REF)
                        .setVersionStateEpoch(77L)
                        .setLifecycleEpoch(2L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE)
                        .build())
                .build());
    when(worldManagementClient.failPreparedWorldInstance(anyLong(), anyLong(), anyLong(), any()))
        .thenAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.FailPreparedWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameInstanceId(Long.toString(invocation.getArgument(1, Long.class)))
                        .setLifecycleEpoch(2L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_FAILED_PRE_ACTIVATION)
                        .build())
                .build());
    when(worldManagementClient.getWorldInstanceLifecycle(anyLong(), anyLong()))
        .thenAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.GetWorldInstanceLifecycleResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameInstanceId(Long.toString(invocation.getArgument(1, Long.class)))
                        .setLifecycleEpoch(2L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE)
                        .build())
                .build());
    when(worldManagementClient.terminateWorldInstance(
            anyLong(), anyLong(), anyLong(), anyString(), anyString()))
        .thenAnswer(invocation ->
            net.firedevops.firemud.worldmanagement.v1.TerminateWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot
                        .newBuilder()
                        .setTenantId(Long.toString(invocation.getArgument(0, Long.class)))
                        .setGameInstanceId(Long.toString(invocation.getArgument(1, Long.class)))
                        .setLifecycleEpoch(4L)
                        .setStatus(
                            net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus
                                .WORLD_INSTANCE_LIFECYCLE_STATUS_TERMINATED)
                        .build())
                .build());
  }

  private AtomicReference<WorldInstanceLifecycleSnapshot> configureRunOwnedWorld(
      StartSessionRequest request) {
    AtomicReference<WorldInstanceLifecycleSnapshot> worldState = new AtomicReference<>();
    when(worldManagementClient.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            any()))
        .thenAnswer(invocation -> {
          if (worldState.get() == null) {
            worldState.set(
                runOwnedWorldSnapshot(
                    request,
                    invocation.getArgument(1, Long.class),
                    1L,
                    WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING,
                    runOwnedBundleRef(request.tenantId())));
          }
          return PrepareWorldInstanceResponse.newBuilder()
              .setWorldInstance(worldState.get())
              .build();
        });
    when(worldManagementClient.getWorldInstanceLifecycle(anyLong(), anyLong()))
        .thenAnswer(invocation ->
            GetWorldInstanceLifecycleResponse.newBuilder()
                .setWorldInstance(worldState.get())
                .build());
    when(worldManagementClient.activatePreparedWorldInstance(anyLong(), anyLong(), anyLong()))
        .thenAnswer(invocation -> {
          WorldInstanceLifecycleSnapshot active =
              runOwnedWorldSnapshot(
                  request,
                  invocation.getArgument(1, Long.class),
                  invocation.getArgument(2, Long.class) + 1L,
                  WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE,
                  runOwnedBundleRef(request.tenantId()));
          worldState.set(active);
          return net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse
              .newBuilder()
              .setWorldInstance(active)
              .build();
        });
    return worldState;
  }

  private static WorldInstanceLifecycleSnapshot runOwnedWorldSnapshot(
      StartSessionRequest request,
      long gameInstanceId,
      long lifecycleEpoch,
      WorldInstanceLifecycleStatus status) {
    return runOwnedWorldSnapshot(
        request, gameInstanceId, lifecycleEpoch, status, "prb:" + request.tenantId() + ":11:77");
  }

  private static WorldInstanceLifecycleSnapshot runOwnedWorldSnapshot(
      StartSessionRequest request,
      long gameInstanceId,
      long lifecycleEpoch,
      WorldInstanceLifecycleStatus status,
      String publishedReleaseBundleRef) {
    return WorldInstanceLifecycleSnapshot.newBuilder()
        .setTenantId(Long.toString(request.tenantId()))
        .setGameInstanceId(Long.toString(gameInstanceId))
        .setGameTemplateId(Long.toString(request.gameTemplateId()))
        .setControlPlaneRequestId(request.controlPlaneRequestId())
        .setLaunchDescriptorId("launch-descriptor-fixture-11")
        .setVersionId("11")
        .setReleaseBundleId("77")
        .setGenerationConfigRevision("genrev-11")
        .setPublishedReleaseBundleRef(publishedReleaseBundleRef)
        .setVersionStateEpoch(77L)
        .setLifecycleEpoch(lifecycleEpoch)
        .setStatus(status)
        .build();
  }

  private GameInstance persistExisting(
      Long id,
      Long tenantId,
      String runtimeVersion,
      String scriptPatchVersion,
      Long ownerAccountId,
      String status) {
    return persistExisting(
        id, tenantId, runtimeVersion, scriptPatchVersion, ownerAccountId, status, null, null);
  }

  private GameInstance persistExisting(
      Long id,
      Long tenantId,
      String runtimeVersion,
      String scriptPatchVersion,
      Long ownerAccountId,
      String status,
      Long scriptPinEpoch,
      String scriptPatchPinnedControlPlaneRequestId) {
    return persistExisting(
        id,
        tenantId,
        runtimeVersion,
        scriptPatchVersion,
        ownerAccountId,
        status,
        null,
        scriptPinEpoch,
        scriptPatchPinnedControlPlaneRequestId);
  }

  private GameInstance persistExisting(
      Long id,
      Long tenantId,
      String runtimeVersion,
      String scriptPatchVersion,
      Long ownerAccountId,
      String status,
      Long scriptPatchBaseVersionId,
      Long scriptPinEpoch,
      String scriptPatchPinnedControlPlaneRequestId) {
    GameInstance instance = new GameInstance();
    instance.setId(id);
    instance.setTenantId(tenantId);
    instance.setRuntimeVersion(runtimeVersion);
    instance.setScriptPatchVersion(scriptPatchVersion);
    instance.setScriptPatchBaseVersionId(scriptPatchBaseVersionId);
    instance.setScriptPinEpoch(scriptPinEpoch);
    instance.setScriptPatchPinnedControlPlaneRequestId(scriptPatchPinnedControlPlaneRequestId);
    instance.setOwnerAccountId(ownerAccountId);
    instance.setStatus(status);
    store.put(id, copyOf(instance));
    return copyOf(instance);
  }

  private static GameInstance copyOf(GameInstance instance) {
    GameInstance copy = new GameInstance();
    copy.setId(instance.getId());
    copy.setTenantId(instance.getTenantId());
    copy.setRuntimeVersion(instance.getRuntimeVersion());
    copy.setScriptPatchVersion(instance.getScriptPatchVersion());
    copy.setScriptPatchBaseVersionId(instance.getScriptPatchBaseVersionId());
    copy.setScriptPinEpoch(instance.getScriptPinEpoch());
    copy.setScriptPatchPinnedControlPlaneRequestId(
        instance.getScriptPatchPinnedControlPlaneRequestId());
    copy.setScriptPatchBaseVersionId(instance.getScriptPatchBaseVersionId());
    copy.setGameTemplateId(instance.getGameTemplateId());
    copy.setLaunchDescriptorId(instance.getLaunchDescriptorId());
    copy.setVersionId(instance.getVersionId());
    copy.setReleaseBundleId(instance.getReleaseBundleId());
    copy.setVersionStateEpoch(instance.getVersionStateEpoch());
    copy.setGenerationConfigRevision(instance.getGenerationConfigRevision());
    copy.setRemapSetId(instance.getRemapSetId());
    copy.setOwnerAccountId(instance.getOwnerAccountId());
    copy.setStatus(instance.getStatus());
    copy.setRowVersion(instance.getRowVersion());
    copy.setRunOwnedStartRequestId(instance.getRunOwnedStartRequestId());
    copy.setRunOwnedStartRequestDigest(instance.getRunOwnedStartRequestDigest());
    copy.setRunOwnedStartPublishedReleaseBundleRef(
        instance.getRunOwnedStartPublishedReleaseBundleRef());
    copy.setRunOwnedStartPreparingEpoch(instance.getRunOwnedStartPreparingEpoch());
    copy.setRunOwnedStartActiveEpoch(instance.getRunOwnedStartActiveEpoch());
    copy.setStopRequestId(instance.getStopRequestId());
    copy.setStopExpectedActiveEpoch(instance.getStopExpectedActiveEpoch());
    return copy;
  }

  private static org.springframework.transaction.support.TransactionOperations
      immediateTransactionOperations() {
    return new org.springframework.transaction.support.TransactionOperations() {
      @Override
      public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
        return action.doInTransaction(
            new org.springframework.transaction.support.SimpleTransactionStatus());
      }
    };
  }
}
