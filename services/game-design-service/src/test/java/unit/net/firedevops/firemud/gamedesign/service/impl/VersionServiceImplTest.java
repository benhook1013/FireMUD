package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.gamedesign.client.AutomationScriptingClient;
import net.firedevops.firemud.gamedesign.client.EntityManagementClient;
import net.firedevops.firemud.gamedesign.client.GameLogicClient;
import net.firedevops.firemud.gamedesign.client.WorldManagementClient;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelection.PublishIntent;
import net.firedevops.firemud.gamedesign.dto.DesignControlPlaneDigestDto;
import net.firedevops.firemud.gamedesign.dto.PluginVersionStatusEventDto;
import net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto;
import net.firedevops.firemud.gamedesign.dto.PublishedPluginVersionDto;
import net.firedevops.firemud.gamedesign.dto.PublishedReleaseBundleDto;
import net.firedevops.firemud.gamedesign.dto.VersionDto;
import net.firedevops.firemud.gamedesign.entity.Game;
import net.firedevops.firemud.gamedesign.entity.PublishAttempt;
import net.firedevops.firemud.gamedesign.entity.PublishedPluginVersion;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.mapper.VersionMapper;
import net.firedevops.firemud.gamedesign.model.PublishAttemptStatus;
import net.firedevops.firemud.gamedesign.model.PublishGateFailureCode;
import net.firedevops.firemud.gamedesign.model.PublishType;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicReceiptRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.PluginVersionStatusEventRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedPluginVersionRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.AssetExportService;
import net.firedevops.firemud.gamedesign.service.ControlPlaneDigestService;
import net.firedevops.firemud.gamedesign.service.MutationOwnerProofUnavailableException;
import net.firedevops.firemud.gamedesign.service.ParsedPluginBundle;
import net.firedevops.firemud.gamedesign.service.PluginBundleIntakeService;
import net.firedevops.firemud.gamedesign.service.PluginBundleStorageService;
import net.firedevops.firemud.gamedesign.service.PluginDistributionManifest;
import net.firedevops.firemud.gamedesign.service.PublishAttemptPendingReconciliationException;
import net.firedevops.firemud.gamedesign.service.PublishAttemptService;
import net.firedevops.firemud.gamedesign.service.PublishGateFailureException;
import net.firedevops.firemud.gamedesign.service.PublishGateService;
import net.firedevops.firemud.gamedesign.service.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.service.RecordedParticipantDigestService;
import net.firedevops.firemud.gamedesign.service.ScriptPatchPublishFailureException;
import net.firedevops.firemud.gamedesign.service.VersionAssetArtifactService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.domain.Pageable;

class VersionServiceImplTest {
  private static final String PUBLISH_REQUEST_ID = "publish-request-1";
  private static final String PARTICIPANT_DEPENDENCY_FAILURE_CODE =
      "PARTICIPANT_DEPENDENCY_UNAVAILABLE";
  private static final String LIVE_ABILITY_DIGEST = "sha256:" + "b".repeat(64);
  private static final String REQUESTED_ABILITY_DIGEST = "sha256:" + "c".repeat(64);
  private static final String MANIFEST_HASH = "sha256:" + "a".repeat(64);
  private static final UUID CANONICAL_TENANT_ID =
      UUID.fromString("12345678-1234-4234-8234-123456789abc");
  private static final UUID CANONICAL_VERSION_ID =
      UUID.fromString("82345678-1234-4234-8234-123456789abc");

  @Mock private VersionRepository versionRepository;
  @Mock private GameRepository gameRepository;
  @Mock private PublishedPluginVersionRepository publishedPluginVersionRepository;
  @Mock private PluginVersionStatusEventRepository pluginVersionStatusEventRepository;
  @Mock private AutomationScriptingClient scriptingClient;
  @Mock private AssetExportService assetExportService;
  @Mock private PublishAttemptService publishAttemptService;
  @Mock private PublishGateService publishGateService;
  @Mock private ControlPlaneDigestService controlPlaneDigestService;
  @Mock private VersionAssetArtifactService versionAssetArtifactService;
  @Mock private PublishedReleaseBundleService publishedReleaseBundleService;
  @Mock private RecordedParticipantDigestService recordedParticipantDigestService;
  @Mock private PluginBundleIntakeService pluginBundleIntakeService;
  @Mock private PluginBundleStorageService pluginBundleStorageService;
  @Mock private VersionPublishCommandServiceImpl publishCommandService;
  @Mock private TemporalVersionPublishOrchestrator temporalPublishOrchestrator;

  private VersionServiceImpl service;

  private static PublishIntent selectedIntent() {
    return new PublishIntent(
        CANONICAL_TENANT_ID,
        CANONICAL_VERSION_ID,
        PUBLISH_REQUEST_ID,
        "1",
        "notes",
        UUID.fromString("33333333-3333-4333-8333-333333333333"),
        UUID.fromString("44444444-4444-4444-8444-444444444444"),
        "sha256:" + "a".repeat(64));
  }

  @BeforeEach
  void setup() throws Exception {
    MockitoAnnotations.openMocks(this);
    VersionMapper mapper = Mappers.getMapper(VersionMapper.class);
    when(publishedPluginVersionRepository.save(any(PublishedPluginVersion.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(publishAttemptService.findByPublishWorkflowId(any(String.class)))
        .thenReturn(Optional.empty());
    doAnswer(
            invocation -> {
              try {
                return ((Supplier<?>) invocation.getArgument(0)).get();
              } catch (RuntimeException ex) {
                throw new PublishAttemptService.ScriptPatchTransactionException(ex);
              }
            })
        .when(publishAttemptService)
        .executeScriptPatchTransaction(any());
    service =
        new VersionServiceImpl(
            versionRepository,
            gameRepository,
            publishedPluginVersionRepository,
            pluginVersionStatusEventRepository,
            mapper,
            publishAttemptService,
            publishGateService,
            controlPlaneDigestService,
            versionAssetArtifactService,
            publishedReleaseBundleService,
            recordedParticipantDigestService,
            pluginBundleIntakeService,
            pluginBundleStorageService,
            publishCommandService,
            Optional.empty());
  }

  @Test
  void publishVersionRequiresCurrentAuthorizationAndOwnerFreeze() {
    IllegalStateException thrown =
        assertThrows(IllegalStateException.class, () -> service.publishVersion(selectedIntent()));

    assertTrue(thrown.getMessage().startsWith("PUBLICATION_AUTHORIZATION_UNAVAILABLE:"));
    verify(publishCommandService, org.mockito.Mockito.never()).reserveSelection(any());
    verify(publishCommandService, org.mockito.Mockito.never())
        .publishFullVersion(
            any(String.class), any(String.class), any(String.class), any(String.class));
    org.mockito.Mockito.verifyNoInteractions(temporalPublishOrchestrator);
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createFullVersionAttempt(any(VersionDto.class), any(String.class), any(String.class));
    verify(publishAttemptService, org.mockito.Mockito.never()).executeFullVersionTransaction(any());
    verify(assetExportService, org.mockito.Mockito.never())
        .exportAssets(any(String.class), any(Integer.class));
    verify(publishGateService, org.mockito.Mockito.never())
        .assertGatePassed(any(VersionDto.class), any(List.class));
  }

  @Test
  void versionStateMutationRefusesBeforeChangingStateEpochOrPersisting() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    version.setVersionState(VersionLifecycleState.DRAFT);
    version.setVersionStateEpoch(4L);
    LocalDateTime originalUpdatedAt = LocalDateTime.parse("2026-10-09T12:00:00");
    version.setUpdatedAt(originalUpdatedAt);
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));

    MutationOwnerProofUnavailableException thrown =
        assertThrows(
            MutationOwnerProofUnavailableException.class,
            () ->
                service.compareAndSetVersionState(
                    "tenant-1", 7L, 4L, VersionLifecycleState.PUBLISHED, "publish"));

    assertEquals("VERSION_STATE_MUTATION_UNAVAILABLE", thrown.errorCode());
    assertEquals(VersionLifecycleState.DRAFT, version.getVersionState());
    assertEquals(4L, version.getVersionStateEpoch());
    assertEquals(originalUpdatedAt, version.getUpdatedAt());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
  }

  @Test
  void versionStateRefusalStillRejectsStaleEpochMissingTenantAndNullState() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    version.setVersionState(VersionLifecycleState.DRAFT);
    version.setVersionStateEpoch(4L);
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    when(versionRepository.findByTenantIdAndId("other-tenant", 7L)).thenReturn(Optional.empty());

    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    service.compareAndSetVersionState(
                        "tenant-1", 7L, 3L, VersionLifecycleState.DRAFT, "retry"))
            .getMessage()
            .startsWith("VERSION_STATE_EPOCH_STALE:"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.compareAndSetVersionState(
                "other-tenant", 7L, 4L, VersionLifecycleState.PUBLISHED, "publish"));
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () -> service.compareAndSetVersionState("tenant-1", 7L, 4L, null, "publish"))
            .getMessage()
            .startsWith("INVALID_ARGUMENT:"));
    assertEquals(VersionLifecycleState.DRAFT, version.getVersionState());
    assertEquals(4L, version.getVersionStateEpoch());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
  }

  @Test
  void versionStateSameStateRequestRemainsAReadOnlyNoOp() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    version.setVersionState(VersionLifecycleState.RETIRED);
    version.setVersionStateEpoch(9L);
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));

    var result =
        service.compareAndSetVersionState(
            "tenant-1", 7L, 9L, VersionLifecycleState.RETIRED, "retry");

    assertEquals(VersionLifecycleState.RETIRED, result.versionState());
    assertEquals(9L, result.versionStateEpoch());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
  }

  @Test
  void legacyFullVersionRequestOnlyDelegatesToRetainedTerminalReplay() throws Exception {
    VersionDto expected =
        new VersionDto(
            10L,
            "tenant-1",
            8,
            VersionLifecycleState.PUBLISHED,
            2L,
            null,
            null,
            false,
            "notes",
            LocalDateTime.now(),
            LocalDateTime.now());
    when(publishCommandService.publishFullVersion(
            "tenant-1",
            "notes",
            PUBLISH_REQUEST_ID,
            "publish:tenant-1:publish-request:" + PUBLISH_REQUEST_ID))
        .thenReturn(expected);

    VersionDto actual = service.replayLegacyFullVersion("tenant-1", "notes", PUBLISH_REQUEST_ID);

    assertEquals(expected, actual);
    verify(publishCommandService)
        .publishFullVersion(
            "tenant-1",
            "notes",
            PUBLISH_REQUEST_ID,
            "publish:tenant-1:publish-request:" + PUBLISH_REQUEST_ID);
    org.mockito.Mockito.verifyNoInteractions(temporalPublishOrchestrator);
  }

  @Test
  void missingManifestFailsBeforeNotificationAndRetainsCanonicalDraft() throws Exception {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version latest = new Version();
    latest.setId(9L);
    latest.setTenantId("tenant-1");
    latest.setVersionNumber(7);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.of(latest));

    Version savedDraft = new Version();
    savedDraft.setId(11L);
    savedDraft.setTenantId("tenant-1");
    savedDraft.setVersionNumber(8);
    savedDraft.setScriptPatchVersion("patch-2");
    savedDraft.setNotes("notes");
    savedDraft.setVersionState(VersionLifecycleState.DRAFT);
    savedDraft.setVersionStateEpoch(1L);
    savedDraft.setBaseVersionId(3L);
    savedDraft.setScriptOnly(true);
    savedDraft.setUpdatedAt(java.time.LocalDateTime.now());
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt pendingAttempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    PublishAttempt failedAttempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.FAILED, 11L, 8, 3L);
    failedAttempt.setFailureCode("SCRIPT_PATCH_MANIFEST_UNAVAILABLE");
    failedAttempt.setFailureMessage(
        "SCRIPT_PATCH_MANIFEST_UNAVAILABLE: the reserved patch has no owner-verified affected-script manifest");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(pendingAttempt), Optional.of(failedAttempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    when(versionRepository.save(any(Version.class))).thenReturn(savedDraft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenReturn(List.of());

    ScriptPatchPublishFailureException firstFailure =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals("SCRIPT_PATCH_MANIFEST_UNAVAILABLE", firstFailure.failureCode());
    org.mockito.Mockito.verifyNoInteractions(scriptingClient);
    verify(versionRepository, times(1)).save(any(Version.class));
    verify(publishAttemptService)
        .createScriptPatchAttempt(
            any(VersionDto.class),
            org.mockito.ArgumentMatchers.eq(
                "publish-script-patch:tenant-1:publish-request:" + PUBLISH_REQUEST_ID),
            org.mockito.ArgumentMatchers.eq(3L),
            org.mockito.ArgumentMatchers.eq(
                PublicationDigestRequestBinding.patch(
                        "tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID)
                    .requestDigest()));
    verify(publishAttemptService)
        .markScriptPatchFailed(
            org.mockito.ArgumentMatchers.eq(binding.derivedWorkflowIdentity()),
            org.mockito.ArgumentMatchers.eq("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"),
            org.mockito.ArgumentMatchers.contains("owner-verified affected-script manifest"));
    verify(versionRepository, org.mockito.Mockito.never()).delete(savedDraft);
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchSucceeded(any(String.class));
    ScriptPatchPublishFailureException replay =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID));

    assertEquals(firstFailure.failureCode(), replay.failureCode());
    assertEquals(firstFailure.getMessage(), replay.getMessage());
    verify(publishAttemptService, times(1))
        .createScriptPatchAttempt(any(), any(String.class), any(Long.class), any(String.class));
    verify(publishGateService, times(1))
        .collectScriptPatchParticipantDigests(any(), any(String.class), any(String.class));
  }

  @Test
  void unsupportedAutomationDigestScopeBlocksScriptPatchBeforeNotification() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version latest = new Version();
    latest.setId(9L);
    latest.setTenantId("tenant-1");
    latest.setVersionNumber(7);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.of(latest));

    Version savedDraft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(versionRepository.save(any(Version.class))).thenReturn(savedDraft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt pendingAttempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(pendingAttempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    when(scriptingClient.getDraftDesignDigestForScriptPatch(
            any(PublicationDigestRequestBinding.class)))
        .thenReturn(
            new PublishParticipantDigestDto(
                "AUTOMATION_SCRIPTING",
                "patch-2",
                3L,
                null,
                null,
                null,
                "UNSUPPORTED_SCOPE",
                "script-patch digest scope is unsupported"));
    when(controlPlaneDigestService.getDigestForScriptPatch(any(VersionDto.class)))
        .thenReturn(
            new DesignControlPlaneDigestDto(
                "tenant-1", "patch-2", "commit-1", "control-plane-digest", 1));

    PublishGateServiceImpl realPublishGate =
        new PublishGateServiceImpl(
            controlPlaneDigestService,
            org.mockito.Mockito.mock(WorldManagementClient.class),
            org.mockito.Mockito.mock(EntityManagementClient.class),
            org.mockito.Mockito.mock(GameLogicClient.class),
            scriptingClient,
            org.mockito.Mockito.mock(SelectedDraftGameLogicReceiptRepository.class));
    VersionServiceImpl composedService = serviceWithPublishGate(realPublishGate);

    PublishGateFailureException thrown =
        assertThrows(
            PublishGateFailureException.class,
            () ->
                composedService.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishGateFailureCode.PARTICIPANT_UNAVAILABLE, thrown.failureCode());
    assertEquals("UNSUPPORTED_SCOPE", thrown.participantFailureCode());
    String workflowId = "publish-script-patch:tenant-1:publish-request:" + PUBLISH_REQUEST_ID;
    ArgumentCaptor<PublicationDigestRequestBinding> bindingCaptor =
        ArgumentCaptor.forClass(PublicationDigestRequestBinding.class);
    verify(scriptingClient).getDraftDesignDigestForScriptPatch(bindingCaptor.capture());
    PublicationDigestRequestBinding observedBinding = bindingCaptor.getValue();
    assertEquals(binding.tenantId(), observedBinding.tenantId());
    assertEquals(binding.scopeKind(), observedBinding.scopeKind());
    assertEquals(binding.baseVersionId(), observedBinding.baseVersionId());
    assertEquals(binding.scriptPatchVersion(), observedBinding.scriptPatchVersion());
    assertEquals(binding.publishRequestId(), observedBinding.publishRequestId());
    assertEquals(binding.derivedWorkflowIdentity(), observedBinding.derivedWorkflowIdentity());
    assertEquals(binding.requestDigest(), observedBinding.requestDigest());
    verify(scriptingClient, org.mockito.Mockito.never())
        .notifyScriptVersionUpdate("tenant-1", 3L, "patch-2", List.of());
    verify(publishAttemptService)
        .markScriptPatchFailed(
            org.mockito.ArgumentMatchers.eq(workflowId),
            org.mockito.ArgumentMatchers.eq(PublishGateFailureCode.PARTICIPANT_UNAVAILABLE.name()),
            org.mockito.ArgumentMatchers.contains("script-patch digest scope is unsupported"));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchSucceeded(any(String.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .recordScriptPatchParticipantDigests(any(String.class), any(List.class));
    verify(versionRepository, times(1)).save(any(Version.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(savedDraft);
    verify(recordedParticipantDigestService, org.mockito.Mockito.never())
        .recordVerifiedDigests(any(String.class), any(), any(String.class), any(List.class));
  }

  @Test
  void concurrentDifferentFailedReceiptOverridesCurrentParticipantFailure() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    Version latest = new Version();
    latest.setId(9L);
    latest.setTenantId("tenant-1");
    latest.setVersionNumber(7);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.of(latest));
    when(versionRepository.save(any(Version.class)))
        .thenReturn(scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes"));

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt concurrentFailure =
        scriptPatchAttempt(binding, PublishAttemptStatus.FAILED, 11L, 8, 3L);
    concurrentFailure.setFailureCode("SCRIPT_PATCH_MANIFEST_UNAVAILABLE");
    concurrentFailure.setFailureMessage("stored manifest failure");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(concurrentFailure));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenThrow(
            new PublishGateFailureException(
                PublishGateFailureCode.PARTICIPANT_UNAVAILABLE,
                "participant observation failed",
                "UNSUPPORTED_SCOPE"));

    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals("SCRIPT_PATCH_MANIFEST_UNAVAILABLE", thrown.failureCode());
    assertEquals("stored manifest failure", thrown.getMessage());
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
  }

  @Test
  void sameStableScriptPatchIdReplaysSucceededAttemptWithoutAllocatingVersion() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.SUCCEEDED, 11L, 8, 3L);
    Version published =
        scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "first notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(published));

    VersionDto replay =
        service.publishScriptPatchVersion(
            "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID);

    assertEquals(11L, replay.id());
    assertEquals("first notes", replay.notes());
    assertEquals(VersionLifecycleState.PUBLISHED, replay.versionState());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
    verify(publishGateService, org.mockito.Mockito.never())
        .collectScriptPatchParticipantDigests(any(), any(), any());
  }

  @Test
  void pendingScriptPatchRetryReplaysConcurrentSuccessWithoutDispatch() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "first notes");
    Version published =
        scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "first notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L))
        .thenReturn(Optional.of(draft), Optional.of(published));

    ScriptPatchPublishFailureException pending =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishAttemptPendingReconciliationException.ERROR_CODE, pending.failureCode());
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());

    attempt.setStatus(PublishAttemptStatus.SUCCEEDED);
    VersionDto result =
        service.publishScriptPatchVersion("tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID);

    assertEquals(11L, result.id());
    assertEquals(VersionLifecycleState.PUBLISHED, result.versionState());
    verify(publishGateService, org.mockito.Mockito.never())
        .collectScriptPatchParticipantDigests(any(), any(), any());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
  }

  @Test
  void sameStableScriptPatchIdReplaysSucceededAttemptAfterActivation() {
    assertSucceededScriptPatchReplayForLifecycle(VersionLifecycleState.ACTIVE);
  }

  @Test
  void sameStableScriptPatchIdReplaysSucceededAttemptAfterRetirement() {
    assertSucceededScriptPatchReplayForLifecycle(VersionLifecycleState.RETIRED);
  }

  @Test
  void sameStableScriptPatchIdRejectsSucceededDraftWithoutAllocatingVersion() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.SUCCEEDED, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "first notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));

    assertThrows(
        IllegalStateException.class,
        () ->
            service.publishScriptPatchVersion(
                "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  private void assertSucceededScriptPatchReplayForLifecycle(VersionLifecycleState lifecycleState) {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.SUCCEEDED, 11L, 8, 3L);
    Version version = scriptPatchVersion(11L, 8, 3L, lifecycleState, "first notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(version));

    VersionDto replay =
        service.publishScriptPatchVersion(
            "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID);

    assertEquals(11L, replay.id());
    assertEquals(lifecycleState, replay.versionState());
    org.mockito.Mockito.verifyNoInteractions(scriptingClient);
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  @Test
  void sameStableScriptPatchIdKeepsPriorPendingAttemptForReconciliation() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "first notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));

    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishAttemptPendingReconciliationException.ERROR_CODE, thrown.failureCode());
    assertTrue(
        thrown.getMessage().contains("owner reconciliation of the original attempt is required"));
    assertTrue(thrown.getCause().getMessage().contains("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"));
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    assertEquals(VersionLifecycleState.DRAFT, draft.getVersionState());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(publishGateService, org.mockito.Mockito.never())
        .collectScriptPatchParticipantDigests(any(), any(String.class), any(String.class));
  }

  @Test
  void failedScriptPatchRecordsStableAttemptAndRetainsDraft() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version latest = new Version();
    latest.setId(9L);
    latest.setTenantId("tenant-1");
    latest.setVersionNumber(7);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.of(latest));

    Version savedDraft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(versionRepository.save(any(Version.class))).thenReturn(savedDraft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt pendingAttempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(pendingAttempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L))
        .thenReturn(Optional.of(savedDraft));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenThrow(
            new PublishGateFailureException(
                PublishGateFailureCode.PARTICIPANT_SCOPE_MISMATCH, "scope mismatch"));

    PublishGateFailureException thrown =
        assertThrows(
            PublishGateFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishGateFailureCode.PARTICIPANT_SCOPE_MISMATCH, thrown.failureCode());
    String workflowId = "publish-script-patch:tenant-1:publish-request:" + PUBLISH_REQUEST_ID;
    verify(publishAttemptService)
        .createScriptPatchAttempt(
            any(VersionDto.class),
            org.mockito.ArgumentMatchers.eq(workflowId),
            org.mockito.ArgumentMatchers.eq(3L),
            org.mockito.ArgumentMatchers.eq(
                PublicationDigestRequestBinding.patch(
                        "tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID)
                    .requestDigest()));
    verify(publishAttemptService)
        .markScriptPatchFailed(
            org.mockito.ArgumentMatchers.eq(workflowId),
            org.mockito.ArgumentMatchers.eq(
                PublishGateFailureCode.PARTICIPANT_SCOPE_MISMATCH.name()),
            org.mockito.ArgumentMatchers.eq("scope mismatch"));
    assertEquals(VersionLifecycleState.DRAFT, savedDraft.getVersionState());
    assertEquals(3L, savedDraft.getBaseVersionId());
    assertEquals("patch-2", savedDraft.getScriptPatchVersion());
    verify(versionRepository, org.mockito.Mockito.never()).delete(savedDraft);
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchSucceeded(any(String.class));
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
  void transientPreDispatchFailureRetainsCanonicalTupleAndReplaysFailure(Status.Code statusCode) {
    Game game = new Game();
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    PublishAttempt pending = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    PublishAttempt failed = scriptPatchAttempt(binding, PublishAttemptStatus.FAILED, 11L, 8, 3L);
    String failureMessage =
        PARTICIPANT_DEPENDENCY_FAILURE_CODE
            + ": participant digest gating encountered a transient dependency failure before notification; exact retries replay this failed receipt; the retained canonical patch tuple requires owner reconciliation before any new request";
    failed.setFailureCode(PARTICIPANT_DEPENDENCY_FAILURE_CODE);
    failed.setFailureMessage(failureMessage);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.empty());
    when(versionRepository.save(any(Version.class))).thenReturn(draft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(pending), Optional.of(failed));
    when(publishGateService.collectScriptPatchParticipantDigests(any(), any(), any()))
        .thenThrow(new StatusRuntimeException(Status.fromCode(statusCode)));

    ScriptPatchPublishFailureException first =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));
    assertEquals(PARTICIPANT_DEPENDENCY_FAILURE_CODE, first.failureCode());
    assertEquals(failureMessage, first.getMessage());
    verify(publishAttemptService)
        .markScriptPatchFailed(
            binding.derivedWorkflowIdentity(), PARTICIPANT_DEPENDENCY_FAILURE_CODE, failureMessage);
    ScriptPatchPublishFailureException replay =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "changed notes", PUBLISH_REQUEST_ID));
    assertEquals(first.failureCode(), replay.failureCode());
    assertEquals(first.getMessage(), replay.getMessage());
    when(versionRepository.findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndScriptOnly(
            "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(draft));
    IllegalArgumentException conflict =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishScriptPatchVersion("tenant-1", 3L, "patch-2", "new", "new-request"));
    assertTrue(conflict.getMessage().startsWith("PUBLISH_SCRIPT_PATCH_IDENTITY_CONFLICT:"));
    assertEquals(VersionLifecycleState.DRAFT, draft.getVersionState());
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(versionRepository).save(any(Version.class));
    verify(scriptingClient, org.mockito.Mockito.never())
        .notifyScriptVersionUpdate(any(), any(), any(), any());
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
  void transientPostGateFailureRecordsFailedReceiptAndReplaysWithoutRecollection(
      Status.Code statusCode) {
    Game game = new Game();
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "original notes");
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.empty());
    when(versionRepository.save(any(Version.class))).thenReturn(draft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(attempt));
    List<PublishParticipantDigestDto> digests = List.of();
    when(publishGateService.collectScriptPatchParticipantDigests(any(), any(), any()))
        .thenReturn(digests);
    StatusRuntimeException dependencyFailure =
        new StatusRuntimeException(Status.fromCode(statusCode));
    doThrow(dependencyFailure)
        .when(recordedParticipantDigestService)
        .assertMatchesRecordedDigests("tenant-1", PublishType.SCRIPT_PATCH, digests);
    // Model the receipt owner's retained result; replay must read it, not repeat participant work.
    doAnswer(
            invocation -> {
              attempt.setStatus(PublishAttemptStatus.FAILED);
              attempt.setFailureCode(invocation.getArgument(1));
              attempt.setFailureMessage(invocation.getArgument(2));
              return null;
            })
        .when(publishAttemptService)
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));

    ScriptPatchPublishFailureException first =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "original notes", PUBLISH_REQUEST_ID));

    assertEquals(PARTICIPANT_DEPENDENCY_FAILURE_CODE, first.failureCode());
    assertEquals(dependencyFailure, first.getCause());
    assertEquals(PublishAttemptStatus.FAILED, attempt.getStatus());
    assertEquals(first.failureCode(), attempt.getFailureCode());
    assertEquals(first.getMessage(), attempt.getFailureMessage());
    assertTrue(first.getMessage().contains("exact retries replay this failed receipt"));
    ScriptPatchPublishFailureException replay =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "changed notes", PUBLISH_REQUEST_ID));

    assertEquals(first.failureCode(), replay.failureCode());
    assertEquals(first.getMessage(), replay.getMessage());
    assertEquals(binding.requestDigest(), attempt.getRequestDigest());
    assertEquals(11L, attempt.getVersionId());
    assertEquals(VersionLifecycleState.DRAFT, draft.getVersionState());
    assertEquals(3L, draft.getBaseVersionId());
    assertEquals("patch-2", draft.getScriptPatchVersion());
    assertEquals("original notes", draft.getNotes());
    verify(publishAttemptService, times(3)).executeScriptPatchTransaction(any());
    verify(publishAttemptService)
        .markScriptPatchFailed(
            binding.derivedWorkflowIdentity(), first.failureCode(), first.getMessage());
    verify(publishAttemptService)
        .createScriptPatchAttempt(
            any(),
            org.mockito.ArgumentMatchers.eq(binding.derivedWorkflowIdentity()),
            org.mockito.ArgumentMatchers.eq(3L),
            org.mockito.ArgumentMatchers.eq(binding.requestDigest()));
    verify(publishGateService).collectScriptPatchParticipantDigests(any(), any(), any());
    verify(publishGateService).assertGatePassed(any(), org.mockito.ArgumentMatchers.eq(digests));
    verify(recordedParticipantDigestService)
        .assertMatchesRecordedDigests("tenant-1", PublishType.SCRIPT_PATCH, digests);
    verify(versionRepository).save(any(Version.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchSucceeded(any(String.class));
    org.mockito.Mockito.verifyNoInteractions(scriptingClient);
  }

  @Test
  void pendingNonDraftCandidateRemainsHeldForReconciliation() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version published = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(published));

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertTrue(thrown.getMessage().startsWith("PUBLISH_ATTEMPT_PENDING_RECONCILIATION_REQUIRED:"));
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    assertEquals(VersionLifecycleState.PUBLISHED, published.getVersionState());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(publishGateService, org.mockito.Mockito.never())
        .collectScriptPatchParticipantDigests(any(), any(String.class), any(String.class));
  }

  @Test
  void ambiguousManifestFailureReceiptTransactionRemainsPendingForExactRetry() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(attempt));
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.empty());
    when(versionRepository.save(any(Version.class))).thenReturn(draft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenReturn(List.of());

    AtomicInteger transactionCalls = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (transactionCalls.incrementAndGet() == 2) {
                throw new IllegalStateException("transaction completion outcome is ambiguous");
              }
              return ((Supplier<?>) invocation.getArgument(0)).get();
            })
        .when(publishAttemptService)
        .executeScriptPatchTransaction(any());

    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishAttemptPendingReconciliationException.ERROR_CODE, thrown.failureCode());
    assertTrue(
        thrown
            .getMessage()
            .startsWith(PublishAttemptPendingReconciliationException.ERROR_CODE + ":"));
    assertEquals("transaction completion outcome is ambiguous", thrown.getCause().getMessage());
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));

    ScriptPatchPublishFailureException retryFailure =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(
        PublishAttemptPendingReconciliationException.ERROR_CODE, retryFailure.failureCode());
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
  }

  @Test
  void manifestUnavailableAfterPassingParticipantGatesFailsAndRetainsCandidate() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.empty());
    when(versionRepository.save(any(Version.class))).thenReturn(draft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenReturn(List.of());
    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals("SCRIPT_PATCH_MANIFEST_UNAVAILABLE", thrown.failureCode());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchSucceeded(any(String.class));
    verify(publishAttemptService)
        .markScriptPatchFailed(
            org.mockito.ArgumentMatchers.eq(binding.derivedWorkflowIdentity()),
            org.mockito.ArgumentMatchers.eq("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"),
            org.mockito.ArgumentMatchers.contains("owner-verified affected-script manifest"));
    verify(versionRepository, org.mockito.Mockito.never()).delete(draft);
  }

  @Test
  void legacyPendingAttemptWithPossibleDispatchRemainsHeldForReconciliation() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertTrue(thrown.getMessage().contains("PUBLISH_ATTEMPT_PENDING_RECONCILIATION_REQUIRED"));
    assertTrue(thrown.getCause().getMessage().contains("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"));
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
  }

  @Test
  void pendingAttemptRemainsHeldWithoutRedispatchOrCleanup() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishAttemptPendingReconciliationException.ERROR_CODE, thrown.failureCode());
    assertTrue(thrown.getCause().getMessage().contains("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"));
    assertEquals(PublishAttemptStatus.PENDING, attempt.getStatus());
    assertEquals(VersionLifecycleState.DRAFT, draft.getVersionState());
    verify(publishAttemptService, org.mockito.Mockito.never())
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
  }

  @Test
  void manifestFailureReceiptWriteErrorRetainsPendingForExactRetry() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version latest = new Version();
    latest.setId(9L);
    latest.setTenantId("tenant-1");
    latest.setVersionNumber(7);
    when(versionRepository.findTopByTenantIdOrderByVersionNumberDesc("tenant-1"))
        .thenReturn(Optional.of(latest));

    Version draft = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    Version draftAfterRollback =
        scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.DRAFT, "notes");
    when(versionRepository.save(any(Version.class))).thenReturn(draft);
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndId("tenant-1", 11L)).thenReturn(Optional.of(draft));
    when(versionRepository.findByTenantIdAndIdForUpdate("tenant-1", 11L))
        .thenReturn(Optional.of(draftAfterRollback));
    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt pendingAttempt =
        scriptPatchAttempt(binding, PublishAttemptStatus.PENDING, 11L, 8, 3L);
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.empty(), Optional.of(pendingAttempt), Optional.of(pendingAttempt));
    when(publishGateService.collectScriptPatchParticipantDigests(
            any(VersionDto.class), any(String.class), any(String.class)))
        .thenReturn(List.of());
    doThrow(new IllegalStateException("failure receipt write failed"))
        .when(publishAttemptService)
        .markScriptPatchFailed(any(String.class), any(String.class), any(String.class));

    ScriptPatchPublishFailureException firstFailure =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "notes", PUBLISH_REQUEST_ID));
    assertEquals(
        PublishAttemptPendingReconciliationException.ERROR_CODE, firstFailure.failureCode());
    assertEquals("failure receipt write failed", firstFailure.getCause().getMessage());
    assertEquals(VersionLifecycleState.DRAFT, draftAfterRollback.getVersionState());
    verify(versionRepository, org.mockito.Mockito.never()).delete(any(Version.class));
    ScriptPatchPublishFailureException replay =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "changed notes", PUBLISH_REQUEST_ID));
    assertEquals(PublishAttemptPendingReconciliationException.ERROR_CODE, replay.failureCode());
    verify(versionRepository).save(any(Version.class));
    verify(publishAttemptService)
        .markScriptPatchFailed(
            org.mockito.ArgumentMatchers.eq(binding.derivedWorkflowIdentity()),
            org.mockito.ArgumentMatchers.eq("SCRIPT_PATCH_MANIFEST_UNAVAILABLE"),
            org.mockito.ArgumentMatchers.contains("owner-verified affected-script manifest"));
    verify(scriptingClient, org.mockito.Mockito.never())
        .notifyScriptVersionUpdate(any(), any(), any(), any());
  }

  @Test
  void sameStableScriptPatchIdRejectsConflictingBaseBeforeAllocatingVersion() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding originalBinding =
        PublicationDigestRequestBinding.patch("tenant-1", "4", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt =
        scriptPatchAttempt(originalBinding, PublishAttemptStatus.PENDING, 11L, 8, 4L);
    when(publishAttemptService.findByPublishWorkflowId(
            "publish-script-patch:tenant-1:publish-request:" + PUBLISH_REQUEST_ID))
        .thenReturn(Optional.of(attempt));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "changed notes", PUBLISH_REQUEST_ID));

    assertTrue(thrown.getMessage().contains("PUBLISH_ATTEMPT_IDENTITY_CONFLICT"));
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  @Test
  void differentStableScriptPatchIdRejectsExistingEffectiveArtifactBeforeAllocatingVersion() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version retained =
        scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "original notes");
    when(versionRepository.findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndScriptOnly(
            "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(retained));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "different notes", "publish-request-2"));

    assertTrue(thrown.getMessage().contains("PUBLISH_SCRIPT_PATCH_IDENTITY_CONFLICT"));
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  @Test
  void sameStableScriptPatchIdReplaysFailedOutcomeWithoutAllocatingVersion() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.FAILED, 11L, 8, 3L);
    attempt.setFailureCode(PublishGateFailureCode.PARTICIPANT_SCOPE_MISMATCH.name());
    attempt.setFailureMessage("scope mismatch");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));

    PublishGateFailureException thrown =
        assertThrows(
            PublishGateFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID));

    assertEquals(PublishGateFailureCode.PARTICIPANT_SCOPE_MISMATCH, thrown.failureCode());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"PUBLISH_FAILED", "LEGACY_REQUEST_IDENTITY_UNAVAILABLE"})
  void sameStableScriptPatchIdPreservesNonGateFailureCodeAndMessage(String failureCode) {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    PublicationDigestRequestBinding binding =
        PublicationDigestRequestBinding.patch("tenant-1", "3", "patch-2", PUBLISH_REQUEST_ID);
    PublishAttempt attempt = scriptPatchAttempt(binding, PublishAttemptStatus.FAILED, 11L, 8, 3L);
    attempt.setFailureCode(failureCode);
    attempt.setFailureMessage("stored terminal failure");
    when(publishAttemptService.findByPublishWorkflowId(binding.derivedWorkflowIdentity()))
        .thenReturn(Optional.of(attempt));

    ScriptPatchPublishFailureException thrown =
        assertThrows(
            ScriptPatchPublishFailureException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "different notes", PUBLISH_REQUEST_ID));

    assertEquals(failureCode, thrown.failureCode());
    assertEquals("stored terminal failure", thrown.getMessage());
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  @Test
  void retainedDraftScriptPatchTupleRejectsFreshPublicationWithoutAllocation() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantIdForUpdate("tenant-1")).thenReturn(game);

    Version retainedDraft =
        scriptPatchVersion(12L, 9, 3L, VersionLifecycleState.DRAFT, "retained draft");
    when(versionRepository.findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndScriptOnly(
            "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(retainedDraft));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishScriptPatchVersion(
                    "tenant-1", 3L, "patch-2", "new notes", "publish-request-2"));

    assertTrue(thrown.getMessage().contains("PUBLISH_SCRIPT_PATCH_IDENTITY_CONFLICT"));
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createScriptPatchAttempt(any(), any(), any(), any());
  }

  private VersionServiceImpl serviceWithPublishGate(PublishGateService gate) {
    return new VersionServiceImpl(
        versionRepository,
        gameRepository,
        publishedPluginVersionRepository,
        pluginVersionStatusEventRepository,
        Mappers.getMapper(VersionMapper.class),
        publishAttemptService,
        gate,
        controlPlaneDigestService,
        versionAssetArtifactService,
        publishedReleaseBundleService,
        recordedParticipantDigestService,
        pluginBundleIntakeService,
        pluginBundleStorageService,
        publishCommandService,
        Optional.empty());
  }

  private PublishAttempt scriptPatchAttempt(
      PublicationDigestRequestBinding binding,
      PublishAttemptStatus status,
      long versionId,
      int versionNumber,
      long baseVersionId) {
    PublishAttempt attempt = new PublishAttempt();
    attempt.setId(101L);
    attempt.setTenantId(binding.tenantId());
    attempt.setPublishWorkflowId(binding.derivedWorkflowIdentity());
    attempt.setPublishType(PublishType.SCRIPT_PATCH);
    attempt.setStatus(status);
    attempt.setVersionId(versionId);
    attempt.setVersionNumber(versionNumber);
    attempt.setScriptPatchVersion(binding.scriptPatchVersion());
    attempt.setBaseVersionId(baseVersionId);
    attempt.setRequestDigest(binding.requestDigest());
    return attempt;
  }

  private Version scriptPatchVersion(
      long id, int versionNumber, long baseVersionId, VersionLifecycleState state, String notes) {
    Version version = new Version();
    version.setId(id);
    version.setTenantId("tenant-1");
    version.setVersionNumber(versionNumber);
    version.setVersionState(state);
    version.setVersionStateEpoch(state == VersionLifecycleState.PUBLISHED ? 2L : 1L);
    version.setScriptPatchVersion("patch-2");
    version.setBaseVersionId(baseVersionId);
    version.setScriptOnly(true);
    version.setNotes(notes);
    version.setCreatedAt(LocalDateTime.now());
    version.setUpdatedAt(LocalDateTime.now());
    return version;
  }

  @Test
  void publishVersionCannotReachPublishGatesWithoutOwnerFreeze() {
    IllegalStateException thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, () -> service.publishVersion(selectedIntent()));

    assertTrue(thrown.getMessage().startsWith("PUBLICATION_AUTHORIZATION_UNAVAILABLE:"));
    verify(publishGateService, org.mockito.Mockito.never()).assertGatePassed(any(), any());
    verify(publishCommandService, org.mockito.Mockito.never())
        .publishFullVersion(
            any(String.class), any(String.class), any(String.class), any(String.class));
  }

  @Test
  void publishVersionDoesNotStartTemporalWorkflowWithoutOwnerFreeze() {
    VersionServiceImpl temporalService =
        new VersionServiceImpl(
            versionRepository,
            gameRepository,
            publishedPluginVersionRepository,
            pluginVersionStatusEventRepository,
            Mappers.getMapper(VersionMapper.class),
            publishAttemptService,
            publishGateService,
            controlPlaneDigestService,
            versionAssetArtifactService,
            publishedReleaseBundleService,
            recordedParticipantDigestService,
            pluginBundleIntakeService,
            pluginBundleStorageService,
            publishCommandService,
            Optional.of(temporalPublishOrchestrator));
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class, () -> temporalService.publishVersion(selectedIntent()));

    assertTrue(thrown.getMessage().startsWith("PUBLICATION_AUTHORIZATION_UNAVAILABLE:"));
    org.mockito.Mockito.verifyNoInteractions(temporalPublishOrchestrator);
    verify(versionRepository, org.mockito.Mockito.never()).save(any(Version.class));
    verify(publishAttemptService, org.mockito.Mockito.never())
        .createFullVersionAttempt(any(VersionDto.class), any(String.class), any(String.class));
    verify(publishAttemptService, org.mockito.Mockito.never()).executeFullVersionTransaction(any());
    verify(assetExportService, org.mockito.Mockito.never())
        .exportAssets(any(String.class), any(Integer.class));
    verify(publishGateService, org.mockito.Mockito.never())
        .assertGatePassed(any(VersionDto.class), any(List.class));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void publishPluginVersionRequiresPublishedBaseVersionAbilityDigestMatch(
      boolean hasOwnerEvidence) {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    PublishedPluginVersion uploaded = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
    uploaded.setAbilitySchemaDigest(REQUESTED_ABILITY_DIGEST);
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(uploaded));
    when(pluginBundleStorageService.loadPluginBundle("tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(new byte[] {1, 2, 3});
    when(pluginBundleIntakeService.parseAndVerify(any()))
        .thenReturn(parsedPluginBundle("plugin-1", "plugin-v1", 7L, REQUESTED_ABILITY_DIGEST));
    when(publishedReleaseBundleService.getPublishedReleaseBundle("tenant-1", 7L))
        .thenReturn(
            publishedReleaseBundle("tenant-1", 7L, hasOwnerEvidence ? LIVE_ABILITY_DIGEST : null));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishPluginVersion(
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    7L,
                    REQUESTED_ABILITY_DIGEST,
                    "bundle-1",
                    1,
                    null,
                    null,
                    "signer-1",
                    false,
                    "ALLOWED",
                    "notes"));

    assertTrue(
        thrown
            .getMessage()
            .contains(hasOwnerEvidence ? "VALIDATION_FAILED_DESIGN" : "lacks exact Game Logic"));
    verify(pluginBundleStorageService, never()).exportPluginAssets(any(), any(), any(), any());
  }

  @Test
  void publishPluginVersionRejectsRevokedSignerMetadata() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1")));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishPluginVersion(
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    7L,
                    LIVE_ABILITY_DIGEST,
                    "bundle-1",
                    1,
                    null,
                    null,
                    "signer-1",
                    true,
                    "ALLOWED",
                    "notes"));

    assertTrue(thrown.getMessage().contains("uploaded plugin bundle metadata"));
  }

  @Test
  void publishPluginVersionRejectsBlockedComponentPolicy() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1")));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishPluginVersion(
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    7L,
                    LIVE_ABILITY_DIGEST,
                    "bundle-1",
                    1,
                    null,
                    null,
                    "signer-1",
                    false,
                    "BLOCKED",
                    "notes"));

    assertTrue(thrown.getMessage().contains("blocked component policy"));
  }

  @Test
  void publishPluginVersionRejectsPublishRequestThatDoesNotMatchUploadedBundleMetadata() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1")));
    when(pluginBundleStorageService.loadPluginBundle("tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(new byte[] {1, 2, 3});
    when(pluginBundleIntakeService.parseAndVerify(any()))
        .thenReturn(parsedPluginBundle("plugin-1", "plugin-v1", 7L, LIVE_ABILITY_DIGEST));
    when(publishedReleaseBundleService.getPublishedReleaseBundle("tenant-1", 7L))
        .thenReturn(publishedReleaseBundle("tenant-1", 7L, LIVE_ABILITY_DIGEST));
    when(pluginBundleStorageService.exportPluginAssets(
            org.mockito.ArgumentMatchers.eq("tenant-1"),
            any(ParsedPluginBundle.class),
            org.mockito.ArgumentMatchers.eq("signer-1"),
            org.mockito.ArgumentMatchers.eq("bundle-1")))
        .thenReturn(new PluginDistributionManifest("", ""));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishPluginVersion(
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    7L,
                    LIVE_ABILITY_DIGEST,
                    "bundle-1",
                    1,
                    "",
                    "",
                    "signer-2",
                    false,
                    "ALLOWED",
                    "notes"));

    assertTrue(thrown.getMessage().contains("uploaded plugin bundle metadata"));
  }

  @Test
  void uploadedBundleRetryLocksBeforeLookupAndCannotOverwritePublishedObject() {
    var retained = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
    retained.setPublicationState(VersionLifecycleState.PUBLISHED);
    when(pluginBundleIntakeService.parseAndVerify(any()))
        .thenReturn(parsedPluginBundle("plugin-1", "plugin-v1", 7L, LIVE_ABILITY_DIGEST));
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(retained));
    assertEquals(
        VersionLifecycleState.PUBLISHED,
        service.uploadPluginBundle("tenant-1", new byte[] {1}, "notes").publicationState());
    var order = org.mockito.Mockito.inOrder(publishedPluginVersionRepository);
    order.verify(publishedPluginVersionRepository).lockPublication("tenant-1", "plugin-1");
    order
        .verify(publishedPluginVersionRepository)
        .findByTenantIdAndPluginIdAndPluginVersionId("tenant-1", "plugin-1", "plugin-v1");
    retained.setBundleDigest("different-original-digest");
    var refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.uploadPluginBundle("tenant-1", new byte[] {1}, "notes"));
    assertTrue(refused.getMessage().startsWith("PLUGIN_VERSION_IMMUTABLE:"));
    assertEquals(VersionLifecycleState.PUBLISHED, retained.getPublicationState());
    verify(publishedPluginVersionRepository, times(2)).lockPublication("tenant-1", "plugin-1");
    org.mockito.Mockito.verifyNoInteractions(pluginBundleStorageService);
    verify(publishedPluginVersionRepository, never()).save(any());
    verify(pluginVersionStatusEventRepository, never()).save(any());
  }

  @Test
  void replacementPublicationIsHeldBeforeAnyExportOrPredecessorMutation() {
    PublishedPluginVersion uploaded = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v2");
    uploaded.setId(15L);
    PublishedPluginVersion predecessor = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
    predecessor.setId(14L);
    predecessor.setPublicationState(VersionLifecycleState.PUBLISHED);
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v2"))
        .thenReturn(Optional.of(uploaded));
    when(publishedPluginVersionRepository.findAllByTenantIdAndPluginIdAndPublicationState(
            "tenant-1", "plugin-1", VersionLifecycleState.PUBLISHED))
        .thenReturn(List.of(predecessor));
    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                service.publishPluginVersion(
                    "tenant-1",
                    "plugin-1",
                    "plugin-v2",
                    7L,
                    LIVE_ABILITY_DIGEST,
                    "bundle-1",
                    1,
                    "",
                    "",
                    "signer-1",
                    false,
                    "ALLOWED",
                    "notes"));
    assertTrue(failure.getMessage().startsWith("PLUGIN_VERSION_IMMUTABLE:"));
    assertEquals(VersionLifecycleState.PUBLISHED, predecessor.getPublicationState());
    var order = org.mockito.Mockito.inOrder(publishedPluginVersionRepository);
    order.verify(publishedPluginVersionRepository).lockPublication("tenant-1", "plugin-1");
    order
        .verify(publishedPluginVersionRepository)
        .findByTenantIdAndPluginIdAndPluginVersionId("tenant-1", "plugin-1", "plugin-v2");
    order
        .verify(publishedPluginVersionRepository)
        .findAllByTenantIdAndPluginIdAndPublicationState(
            "tenant-1", "plugin-1", VersionLifecycleState.PUBLISHED);
    verify(publishedPluginVersionRepository, org.mockito.Mockito.never()).save(any());
    verify(pluginVersionStatusEventRepository, org.mockito.Mockito.never()).save(any());
    org.mockito.Mockito.verifyNoInteractions(pluginBundleStorageService);
  }

  @Test
  void firstPublicationAndExactCompletedRetryStillWorkDuringHold() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    PublishedPluginVersion uploaded = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v2");
    uploaded.setId(15L);
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v2"))
        .thenReturn(Optional.of(uploaded));
    when(pluginBundleStorageService.loadPluginBundle("tenant-1", "plugin-1", "plugin-v2"))
        .thenReturn(new byte[] {1, 2, 3});
    when(pluginBundleIntakeService.parseAndVerify(any()))
        .thenReturn(parsedPluginBundle("plugin-1", "plugin-v2", 7L, LIVE_ABILITY_DIGEST));
    when(publishedReleaseBundleService.getPublishedReleaseBundle("tenant-1", 7L))
        .thenReturn(publishedReleaseBundle("tenant-1", 7L, LIVE_ABILITY_DIGEST));
    when(pluginBundleStorageService.exportPluginAssets(
            org.mockito.ArgumentMatchers.eq("tenant-1"), any(ParsedPluginBundle.class),
            org.mockito.ArgumentMatchers.eq("signer-1"),
                org.mockito.ArgumentMatchers.eq("bundle-1")))
        .thenReturn(new PluginDistributionManifest("manifest-hash", "manifest-path"));
    when(publishedPluginVersionRepository.findAllByTenantIdAndPluginIdAndPublicationState(
            "tenant-1", "plugin-1", VersionLifecycleState.PUBLISHED))
        .thenReturn(List.of());
    when(publishedPluginVersionRepository.save(any(PublishedPluginVersion.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    for (int attempt = 0; attempt < 2; attempt++) {
      var published =
          service.publishPluginVersion(
              "tenant-1",
              "plugin-1",
              "plugin-v2",
              7L,
              LIVE_ABILITY_DIGEST,
              "bundle-1",
              1,
              "",
              "",
              "signer-1",
              false,
              "ALLOWED",
              "notes");
      assertEquals(VersionLifecycleState.PUBLISHED, published.publicationState());
      assertEquals("manifest-hash", published.distributionManifestHash());
    }
    verify(pluginBundleStorageService, times(1)).exportPluginAssets(any(), any(), any(), any());
    verify(pluginVersionStatusEventRepository, times(1)).save(any());
  }

  @Test
  void publishPluginVersionRejectsTerminalRowsWithoutMutation() {
    for (VersionLifecycleState terminalState :
        List.of(VersionLifecycleState.SUPERSEDED, VersionLifecycleState.REVOKED_DESIGN)) {
      PublishedPluginVersion terminal = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
      terminal.setPublicationState(terminalState);
      when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
              "tenant-1", "plugin-1", "plugin-v1"))
          .thenReturn(Optional.of(terminal));

      IllegalArgumentException thrown =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  service.publishPluginVersion(
                      "tenant-1",
                      "plugin-1",
                      "plugin-v1",
                      7L,
                      LIVE_ABILITY_DIGEST,
                      "bundle-1",
                      1,
                      "",
                      "",
                      "signer-1",
                      false,
                      "ALLOWED",
                      "notes"));

      assertTrue(thrown.getMessage().startsWith("PLUGIN_VERSION_IMMUTABLE:"));
      assertTrue(thrown.getMessage().contains("terminal plugin version"));
      assertEquals(terminalState, terminal.getPublicationState());
    }

    verify(publishedPluginVersionRepository, org.mockito.Mockito.never())
        .save(any(PublishedPluginVersion.class));
    verify(pluginBundleStorageService, org.mockito.Mockito.never())
        .loadPluginBundle(any(), any(), any());
    verify(pluginVersionStatusEventRepository, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void revokePluginVersionTransitionsToRevokedDesignAndAppendsEvent() {
    PublishedPluginVersion published = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
    published.setPublicationState(VersionLifecycleState.PUBLISHED);
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(published));
    when(publishedPluginVersionRepository.save(any(PublishedPluginVersion.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    PublishedPluginVersionDto revoked =
        service.revokePluginVersion("tenant-1", "plugin-1", "plugin-v1", "signer_revoked");

    assertEquals(VersionLifecycleState.REVOKED_DESIGN, revoked.publicationState());
    assertEquals("signer_revoked", revoked.statusReason());
    verify(pluginVersionStatusEventRepository).save(any());
  }

  @Test
  void getDesignControlPlaneDigestUsesStoredVersionScope() {
    Version version = new Version();
    version.setId(7L);
    version.setTenantId("tenant-1");
    version.setVersionNumber(8);
    version.setVersionState(VersionLifecycleState.PUBLISHED);
    version.setVersionStateEpoch(2L);
    version.setUpdatedAt(java.time.LocalDateTime.now());
    when(versionRepository.findByTenantIdAndId("tenant-1", 7L)).thenReturn(Optional.of(version));
    when(controlPlaneDigestService.getDigestForVersion(any(VersionDto.class)))
        .thenReturn(new DesignControlPlaneDigestDto("tenant-1", "7", "version:7", "digest-1", 1));

    DesignControlPlaneDigestDto dto = service.getDesignControlPlaneDigest("tenant-1", 7L);

    assertEquals("digest-1", dto.contentDigest());
  }

  @Test
  void getPublishedScriptPatchVersionRejectsMissingBaseScope() {
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getPublishedScriptPatchVersion("tenant-1", 3L, "patch-2"));
  }

  @ParameterizedTest
  @EnumSource(
      value = VersionLifecycleState.class,
      names = {"PUBLISHED", "ACTIVE", "RETIRED"})
  void getPublishedScriptPatchVersionReadsRetainedPublicationStates(VersionLifecycleState state) {
    Version retained = scriptPatchVersion(11L, 8, 3L, state, "notes");
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(retained));

    VersionDto result = service.getPublishedScriptPatchVersion("tenant-1", 3L, "patch-2");

    assertEquals(state, result.versionState());
    assertEquals(11L, result.id());
  }

  @Test
  void getPublishedScriptPatchVersionRejectsAmbiguousBaseScope() {
    Version first = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "notes");
    Version second = scriptPatchVersion(12L, 9, 3L, VersionLifecycleState.PUBLISHED, "notes");
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(first, second));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getPublishedScriptPatchVersion("tenant-1", 3L, "patch-2"));
  }

  @Test
  void getPublishedScriptPatchVersionRejectsNonPositiveBase() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.getPublishedScriptPatchVersion("tenant-1", 0L, "patch-2"));
    verify(versionRepository, times(0))
        .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
            any(), any(), any());
  }

  @Test
  void getPublishedPluginVersionRejectsUnpublishedVersion() {
    PublishedPluginVersion uploaded = uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
    when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
            "tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(Optional.of(uploaded));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getPublishedPluginVersion("tenant-1", "plugin-1", "plugin-v1"));
  }

  @Test
  void getPublishedPluginVersionReadsHistoricalTerminalVersions() {
    for (VersionLifecycleState state :
        List.of(VersionLifecycleState.SUPERSEDED, VersionLifecycleState.REVOKED_DESIGN)) {
      PublishedPluginVersion historical =
          uploadedPluginVersion("tenant-1", "plugin-1", "plugin-v1");
      historical.setPublicationState(state);
      when(publishedPluginVersionRepository.findByTenantIdAndPluginIdAndPluginVersionId(
              "tenant-1", "plugin-1", "plugin-v1"))
          .thenReturn(Optional.of(historical));

      assertEquals(
          state,
          service
              .getPublishedPluginVersion("tenant-1", "plugin-1", "plugin-v1")
              .publicationState());
    }
  }

  @Test
  void getDesignControlPlaneDigestForScriptPatchRejectsMissingPublishedScope() {
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 3L, "patch-2"));
    verify(controlPlaneDigestService, org.mockito.Mockito.never())
        .getDigestForScriptPatch(any(VersionDto.class));
  }

  @ParameterizedTest
  @EnumSource(
      value = VersionLifecycleState.class,
      names = {"PUBLISHED", "ACTIVE", "RETIRED"})
  void getDesignControlPlaneDigestForScriptPatchReadsRetainedPublicationStates(
      VersionLifecycleState state) {
    Version retained = scriptPatchVersion(11L, 8, 3L, state, "notes");
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(retained));
    when(controlPlaneDigestService.getDigestForScriptPatch(any(VersionDto.class)))
        .thenReturn(
            new DesignControlPlaneDigestDto(
                "tenant-1", "patch-2", "script-patch:patch-2", "digest-1", 1));

    DesignControlPlaneDigestDto result =
        service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 3L, "patch-2");

    assertEquals("digest-1", result.contentDigest());
    ArgumentCaptor<VersionDto> versionCaptor = ArgumentCaptor.forClass(VersionDto.class);
    verify(controlPlaneDigestService).getDigestForScriptPatch(versionCaptor.capture());
    assertEquals(state, versionCaptor.getValue().versionState());
  }

  @Test
  void getDesignControlPlaneDigestForScriptPatchRejectsWrongBaseScope() {
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 99L, "patch-2"))
        .thenReturn(List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 99L, "patch-2"));
    verify(controlPlaneDigestService, org.mockito.Mockito.never())
        .getDigestForScriptPatch(any(VersionDto.class));
  }

  @Test
  void getDesignControlPlaneDigestForScriptPatchRejectsAmbiguousSamePatchScope() {
    Version first = scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "first");
    Version second = scriptPatchVersion(12L, 9, 3L, VersionLifecycleState.PUBLISHED, "second");
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(first, second));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 3L, "patch-2"));
    verify(controlPlaneDigestService, org.mockito.Mockito.never())
        .getDigestForScriptPatch(any(VersionDto.class));
  }

  @Test
  void getDesignControlPlaneDigestForScriptPatchKeepsSamePatchBasesSeparate() {
    Version baseThree =
        scriptPatchVersion(11L, 8, 3L, VersionLifecycleState.PUBLISHED, "base-three");
    Version baseFour = scriptPatchVersion(12L, 9, 4L, VersionLifecycleState.PUBLISHED, "base-four");
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 3L, "patch-2"))
        .thenReturn(List.of(baseThree));
    when(versionRepository
            .findByTenantIdAndBaseVersionIdAndScriptPatchVersionAndPublishedScriptOnly(
                "tenant-1", 4L, "patch-2"))
        .thenReturn(List.of(baseFour));
    when(controlPlaneDigestService.getDigestForScriptPatch(any(VersionDto.class)))
        .thenReturn(
            new DesignControlPlaneDigestDto("tenant-1", "patch-2", "commit-1", "digest", 1));

    service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 3L, "patch-2");
    service.getDesignControlPlaneDigestForScriptPatch("tenant-1", 4L, "patch-2");

    ArgumentCaptor<VersionDto> versionCaptor = ArgumentCaptor.forClass(VersionDto.class);
    verify(controlPlaneDigestService, times(2)).getDigestForScriptPatch(versionCaptor.capture());
    assertEquals(11L, versionCaptor.getAllValues().get(0).id());
    assertEquals(3L, versionCaptor.getAllValues().get(0).baseVersionId());
    assertEquals(12L, versionCaptor.getAllValues().get(1).id());
    assertEquals(4L, versionCaptor.getAllValues().get(1).baseVersionId());
  }

  @Test
  void listPublishedPluginVersionsUsesRepositoryFiltersAndLimitClamp() {
    PublishedPluginVersion newer = new PublishedPluginVersion();
    newer.setId(22L);
    newer.setTenantId("tenant-1");
    newer.setPluginId("plugin-1");
    newer.setPluginVersionId("plugin-v2");
    newer.setBaseVersionId(7L);
    newer.setPublicationState(VersionLifecycleState.PUBLISHED);
    newer.setAbilitySchemaDigest("ability-2");
    newer.setBundleDigest("bundle-2");
    newer.setManifestSchemaVersion(1);
    newer.setSignerKeyId("signer-2");
    newer.setSignerRevoked(false);
    newer.setComponentPolicyDecision("REPORT_ONLY");
    newer.setLastChangedAt(LocalDateTime.parse("2026-04-22T10:00:00"));

    when(publishedPluginVersionRepository.listPublishedPluginVersions(
            org.mockito.ArgumentMatchers.eq("tenant-1"),
            org.mockito.ArgumentMatchers.eq("plugin-1"),
            org.mockito.ArgumentMatchers.eq(VersionLifecycleState.PUBLISHED),
            org.mockito.ArgumentMatchers.eq(LocalDateTime.parse("2026-04-20T10:00:00")),
            isNull(),
            any(Pageable.class)))
        .thenReturn(List.of(newer));

    List<PublishedPluginVersionDto> results =
        service.listPublishedPluginVersions(
            "tenant-1",
            "plugin-1",
            VersionLifecycleState.PUBLISHED,
            LocalDateTime.parse("2026-04-20T10:00:00"),
            null,
            500);

    assertEquals(1, results.size());
    assertEquals("plugin-v2", results.get(0).pluginVersionId());
    org.mockito.ArgumentCaptor<Pageable> pageableCaptor =
        org.mockito.ArgumentCaptor.forClass(Pageable.class);
    verify(publishedPluginVersionRepository)
        .listPublishedPluginVersions(
            org.mockito.ArgumentMatchers.eq("tenant-1"),
            org.mockito.ArgumentMatchers.eq("plugin-1"),
            org.mockito.ArgumentMatchers.eq(VersionLifecycleState.PUBLISHED),
            org.mockito.ArgumentMatchers.eq(LocalDateTime.parse("2026-04-20T10:00:00")),
            isNull(),
            pageableCaptor.capture());
    assertEquals(200, pageableCaptor.getValue().getPageSize());
  }

  @Test
  void listPublishedPluginVersionsRejectsInvertedTimeWindow() {
    IllegalArgumentException thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () ->
                service.listPublishedPluginVersions(
                    "tenant-1",
                    "",
                    null,
                    LocalDateTime.parse("2026-04-22T10:00:00"),
                    LocalDateTime.parse("2026-04-20T10:00:00"),
                    10));

    assertTrue(thrown.getMessage().contains("changedAfter"));
  }

  @Test
  void listPluginVersionStatusEventsUsesRepositoryFiltersAndLimitClamp() {
    net.firedevops.firemud.gamedesign.entity.PluginVersionStatusEvent event =
        new net.firedevops.firemud.gamedesign.entity.PluginVersionStatusEvent();
    event.setEventId("ppse-1");
    event.setTenantId("tenant-1");
    event.setPluginId("plugin-1");
    event.setPluginVersionId("plugin-v1");
    event.setPreviousPublicationState(VersionLifecycleState.SIGNATURE_VERIFIED);
    event.setNewPublicationState(VersionLifecycleState.PUBLISHED);
    event.setStatusReason("published");
    event.setObservedAt(java.time.Instant.parse("2026-04-26T10:00:00Z"));
    when(pluginVersionStatusEventRepository.findEvents(
            org.mockito.ArgumentMatchers.eq("tenant-1"),
            org.mockito.ArgumentMatchers.eq("plugin-1"),
            org.mockito.ArgumentMatchers.eq("plugin-v1"),
            org.mockito.ArgumentMatchers.eq(VersionLifecycleState.PUBLISHED),
            org.mockito.ArgumentMatchers.eq(java.time.Instant.parse("2026-04-25T10:00:00Z")),
            isNull(),
            any(Pageable.class)))
        .thenReturn(List.of(event));

    List<PluginVersionStatusEventDto> results =
        service.listPluginVersionStatusEvents(
            "tenant-1",
            "plugin-1",
            "plugin-v1",
            VersionLifecycleState.PUBLISHED,
            LocalDateTime.parse("2026-04-25T10:00:00"),
            null,
            500);

    assertEquals(1, results.size());
    assertEquals("ppse-1", results.get(0).eventId());
    org.mockito.ArgumentCaptor<Pageable> pageableCaptor =
        org.mockito.ArgumentCaptor.forClass(Pageable.class);
    verify(pluginVersionStatusEventRepository)
        .findEvents(
            org.mockito.ArgumentMatchers.eq("tenant-1"),
            org.mockito.ArgumentMatchers.eq("plugin-1"),
            org.mockito.ArgumentMatchers.eq("plugin-v1"),
            org.mockito.ArgumentMatchers.eq(VersionLifecycleState.PUBLISHED),
            org.mockito.ArgumentMatchers.eq(java.time.Instant.parse("2026-04-25T10:00:00Z")),
            isNull(),
            pageableCaptor.capture());
    assertEquals(200, pageableCaptor.getValue().getPageSize());
  }

  @Test
  void listVersionsUsesTenantScopedOrdering() {
    Game game = new Game();
    game.setId(1L);
    game.setTenantId("tenant-1");
    when(gameRepository.findByTenantId("tenant-1")).thenReturn(game);

    Version one = new Version();
    one.setId(1L);
    one.setTenantId("tenant-1");
    one.setVersionNumber(1);
    one.setVersionState(VersionLifecycleState.PUBLISHED);
    one.setVersionStateEpoch(2L);
    one.setUpdatedAt(java.time.LocalDateTime.now());
    Version two = new Version();
    two.setId(2L);
    two.setTenantId("tenant-1");
    two.setVersionNumber(2);
    two.setVersionState(VersionLifecycleState.PUBLISHED);
    two.setVersionStateEpoch(2L);
    two.setUpdatedAt(java.time.LocalDateTime.now());
    when(versionRepository.findAllByTenantIdOrderByVersionNumberAsc("tenant-1"))
        .thenReturn(List.of(one, two));

    List<VersionDto> versions = service.listVersions("tenant-1");

    assertEquals(2, versions.size());
    assertTrue(versions.get(0).versionNumber() < versions.get(1).versionNumber());
    verify(versionRepository).findAllByTenantIdOrderByVersionNumberAsc("tenant-1");
  }

  private PublishedReleaseBundleDto publishedReleaseBundle(
      String tenantId, long versionId, String gameLogicAbilityDigest) {
    return new PublishedReleaseBundleDto(
        1L,
        tenantId,
        versionId,
        7,
        "v1",
        "workflow-1",
        MANIFEST_HASH,
        List.of("manifest.json"),
        List.of(
            new PublishParticipantDigestDto(
                "AUTOMATION_SCRIPTING",
                String.valueOf(versionId),
                "version:" + versionId,
                REQUESTED_ABILITY_DIGEST,
                6,
                null,
                null),
            new PublishParticipantDigestDto(
                "GAME_LOGIC",
                String.valueOf(versionId),
                null,
                "version:" + versionId,
                "a".repeat(64),
                1,
                gameLogicAbilityDigest,
                null,
                null)),
        "genrev-1",
        false,
        null,
        LocalDateTime.parse("2026-04-26T10:00:00"),
        CANONICAL_TENANT_ID,
        CANONICAL_VERSION_ID,
        "opaque-release-reference-from-owner",
        1,
        List.of(
            new PublishedArtifactDigest(
                "manifest.json",
                "manifest",
                "artifacts/sha256/" + "b".repeat(64),
                "sha256:" + "b".repeat(64),
                "application/json",
                1)));
  }

  private PublishedPluginVersion uploadedPluginVersion(
      String tenantId, String pluginId, String pluginVersionId) {
    PublishedPluginVersion entity = new PublishedPluginVersion();
    entity.setId(15L);
    entity.setTenantId(tenantId);
    entity.setPluginId(pluginId);
    entity.setPluginVersionId(pluginVersionId);
    entity.setBaseVersionId(7L);
    entity.setPublicationState(VersionLifecycleState.SIGNATURE_VERIFIED);
    entity.setAbilitySchemaDigest(LIVE_ABILITY_DIGEST);
    entity.setBundleDigest("bundle-1");
    entity.setManifestSchemaVersion(1);
    entity.setDistributionManifestHash("");
    entity.setDistributionManifestPath("");
    entity.setSignerKeyId("signer-1");
    entity.setSignerRevoked(false);
    entity.setComponentPolicyDecision("UNSPECIFIED");
    entity.setNotes("notes");
    entity.setStatusReason("");
    entity.setLastChangedAt(LocalDateTime.parse("2026-04-26T10:00:00"));
    return entity;
  }

  private ParsedPluginBundle parsedPluginBundle(
      String pluginId, String pluginVersionId, long baseVersionId, String abilitySchemaDigest) {
    return new ParsedPluginBundle(
        pluginId,
        pluginVersionId,
        baseVersionId,
        abilitySchemaDigest,
        "bundle-1",
        1,
        "signer-1",
        List.of(),
        java.util.Map.of("plugin-manifest.json", new byte[] {1}));
  }
}
