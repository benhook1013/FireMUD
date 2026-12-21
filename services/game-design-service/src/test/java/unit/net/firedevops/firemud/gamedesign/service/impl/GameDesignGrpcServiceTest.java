package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.UnknownFieldSet;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AdminRoleGuard;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelection.PublishIntent;
import net.firedevops.firemud.gamedesign.dto.AppliedWorldDesignMutationDto;
import net.firedevops.firemud.gamedesign.dto.DesignControlPlaneDigestDto;
import net.firedevops.firemud.gamedesign.dto.PluginVersionStatusEventDto;
import net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto;
import net.firedevops.firemud.gamedesign.dto.PublishedPluginVersionDto;
import net.firedevops.firemud.gamedesign.dto.PublishedReleaseBundleDto;
import net.firedevops.firemud.gamedesign.dto.RevisionDto;
import net.firedevops.firemud.gamedesign.dto.TemplateRemapEntryDto;
import net.firedevops.firemud.gamedesign.dto.TemplateRemapSetDto;
import net.firedevops.firemud.gamedesign.dto.VersionDto;
import net.firedevops.firemud.gamedesign.dto.VersionStateDto;
import net.firedevops.firemud.gamedesign.model.PublishGateFailureCode;
import net.firedevops.firemud.gamedesign.model.TemplateRemapSetStatus;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.service.GameAuthoredHelpTopicService;
import net.firedevops.firemud.gamedesign.service.LaunchDescriptorService;
import net.firedevops.firemud.gamedesign.service.MutationOwnerProofUnavailableException;
import net.firedevops.firemud.gamedesign.service.PingService;
import net.firedevops.firemud.gamedesign.service.PublishAttemptPendingReconciliationException;
import net.firedevops.firemud.gamedesign.service.PublishGateFailureException;
import net.firedevops.firemud.gamedesign.service.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.service.RevisionService;
import net.firedevops.firemud.gamedesign.service.ScriptPatchPublishFailureException;
import net.firedevops.firemud.gamedesign.service.SettingsAuthorityService;
import net.firedevops.firemud.gamedesign.service.TemplateRemapSetService;
import net.firedevops.firemud.gamedesign.service.VersionAssetArtifactService;
import net.firedevops.firemud.gamedesign.service.VersionService;
import net.firedevops.firemud.gamedesign.v1.ApproveTemplateRemapSetRequest;
import net.firedevops.firemud.gamedesign.v1.ApproveTemplateRemapSetResponse;
import net.firedevops.firemud.gamedesign.v1.CompareAndSetVersionStateRequest;
import net.firedevops.firemud.gamedesign.v1.CompareAndSetVersionStateResponse;
import net.firedevops.firemud.gamedesign.v1.CreateTemplateRemapSetRequest;
import net.firedevops.firemud.gamedesign.v1.CreateTemplateRemapSetResponse;
import net.firedevops.firemud.gamedesign.v1.GetDesignControlPlaneDigestRequest;
import net.firedevops.firemud.gamedesign.v1.GetDesignControlPlaneDigestResponse;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorResponse;
import net.firedevops.firemud.gamedesign.v1.GetPublishedPluginVersionRequest;
import net.firedevops.firemud.gamedesign.v1.GetPublishedPluginVersionResponse;
import net.firedevops.firemud.gamedesign.v1.GetPublishedReleaseBundleRequest;
import net.firedevops.firemud.gamedesign.v1.GetPublishedReleaseBundleResponse;
import net.firedevops.firemud.gamedesign.v1.GetPublishedScriptPatchVersionRequest;
import net.firedevops.firemud.gamedesign.v1.GetPublishedScriptPatchVersionResponse;
import net.firedevops.firemud.gamedesign.v1.GetTemplateRemapSetRequest;
import net.firedevops.firemud.gamedesign.v1.GetTemplateRemapSetResponse;
import net.firedevops.firemud.gamedesign.v1.ListPluginVersionStatusEventsRequest;
import net.firedevops.firemud.gamedesign.v1.ListPluginVersionStatusEventsResponse;
import net.firedevops.firemud.gamedesign.v1.ListPluginVersionStatusesRequest;
import net.firedevops.firemud.gamedesign.v1.ListPluginVersionStatusesResponse;
import net.firedevops.firemud.gamedesign.v1.PluginComponentPolicyDecision;
import net.firedevops.firemud.gamedesign.v1.PublishPluginVersionRequest;
import net.firedevops.firemud.gamedesign.v1.PublishPluginVersionResponse;
import net.firedevops.firemud.gamedesign.v1.PublishScriptPatchVersionRequest;
import net.firedevops.firemud.gamedesign.v1.PublishScriptPatchVersionResponse;
import net.firedevops.firemud.gamedesign.v1.PublishVersionRequest;
import net.firedevops.firemud.gamedesign.v1.PublishVersionResponse;
import net.firedevops.firemud.gamedesign.v1.ResolveLaunchDescriptorRequest;
import net.firedevops.firemud.gamedesign.v1.ResolveLaunchDescriptorResponse;
import net.firedevops.firemud.gamedesign.v1.RevokePluginVersionRequest;
import net.firedevops.firemud.gamedesign.v1.RevokePluginVersionResponse;
import net.firedevops.firemud.gamedesign.v1.SaveRevisionRequest;
import net.firedevops.firemud.gamedesign.v1.SaveRevisionResponse;
import net.firedevops.firemud.gamedesign.v1.TombstoneVersionAssetsRequest;
import net.firedevops.firemud.gamedesign.v1.TombstoneVersionAssetsResponse;
import net.firedevops.firemud.gamedesign.v1.UploadPluginBundleRequest;
import net.firedevops.firemud.gamedesign.v1.UploadPluginBundleResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationResult;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

class GameDesignGrpcServiceTest {
  private static final UUID CANONICAL_TENANT_ID =
      UUID.fromString("12345678-1234-4234-8234-123456789abc");
  private static final UUID CANONICAL_VERSION_ID =
      UUID.fromString("82345678-1234-4234-8234-123456789abc");
  private static final UUID AUTHORED_SOURCE_OPERATION_ID =
      UUID.fromString("22345678-1234-4234-8234-123456789abc");

  private final PingService pingService = Mockito.mock(PingService.class);
  private final RevisionService revisionService = Mockito.mock(RevisionService.class);
  private final VersionService versionService = Mockito.mock(VersionService.class);
  private final LaunchDescriptorService launchDescriptorService =
      Mockito.mock(LaunchDescriptorService.class);
  private final CompleteLaunchBindingService completeLaunchBindingService =
      Mockito.mock(CompleteLaunchBindingService.class);
  private final TemplateRemapSetService templateRemapSetService =
      Mockito.mock(TemplateRemapSetService.class);
  private final VersionAssetArtifactService versionAssetArtifactService =
      Mockito.mock(VersionAssetArtifactService.class);
  private final SettingsAuthorityService settingsAuthorityService =
      Mockito.mock(SettingsAuthorityService.class);
  private final GameAuthoredHelpTopicService gameAuthoredHelpTopicService =
      Mockito.mock(GameAuthoredHelpTopicService.class);
  private final TemporalVersionPublishWorkflowMetadataResolver publishWorkflowMetadataResolver =
      new TemporalVersionPublishWorkflowMetadataResolver(Optional.empty(), Optional.empty());
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final GameDesignGrpcService service =
      new GameDesignGrpcService(
          pingService,
          revisionService,
          versionService,
          launchDescriptorService,
          completeLaunchBindingService,
          templateRemapSetService,
          versionAssetArtifactService,
          settingsAuthorityService,
          gameAuthoredHelpTopicService,
          publishWorkflowMetadataResolver,
          meterRegistry);

  @Test
  void saveRevisionReturnsAppliedWorldMutation() {
    Mockito.when(revisionService.saveRevision(Mockito.any()))
        .thenReturn(
            new RevisionDto(
                21L,
                "tenant-1",
                7L,
                9L,
                "{\"kind\":\"world\"}",
                "WORLD_DESIGN_MUTATION",
                "rev-1",
                null,
                new AppliedWorldDesignMutationDto(
                    "WORLD_DESIGN_MUTATION_RESULT_APPLIED", "44", 2L, 5L),
                LocalDateTime.parse("2026-04-22T09:00:00")));

    AtomicReference<SaveRevisionResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.saveRevision(
          SaveRevisionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setVersionId(7L)
              .setAuthorAccountId(9L)
              .setRevisionKind("WORLD_DESIGN_MUTATION")
              .setData("{\"kind\":\"world\"}")
              .setWorldDesignMutation(
                  net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision.newBuilder()
                      .setLogicalRevisionId("rev-1")
                      .setCommitId("commit-1")
                      .setOperation(
                          WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
                      .setAggregateType(WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
                      .setAggregateId("44")
                      .setExpectedDraftRevisionEpoch(1L)
                      .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
                      .setScopeId("44")
                      .setRegion(RegionDesignMutation.newBuilder().setName("Region A").build())
                      .build())
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(21L, ref.get().getRevisionId());
    assertEquals(
        WorldDesignMutationResult.WORLD_DESIGN_MUTATION_RESULT_APPLIED,
        ref.get().getAppliedWorldDesignMutation().getResult());
    assertEquals("44", ref.get().getAppliedWorldDesignMutation().getAggregateId());
  }

  @Test
  void launchReadProjectionMapperReturnsCanonicalAttestationWithoutWorkflowMetadata() {
    PublishedReleaseBundleDto source =
        new PublishedReleaseBundleDto(
            11L,
            "tenant-1",
            7L,
            8,
            "v1",
            "workflow-1",
            "abc123",
            List.of("logo.png", "manifest.json"),
            List.of(
                new PublishParticipantDigestDto(
                    "GAME_DESIGN_CONTROL_PLANE",
                    "7",
                    null,
                    "version:7",
                    "digest-1",
                    1,
                    null,
                    null,
                    null),
                new PublishParticipantDigestDto(
                    "GAME_LOGIC",
                    "7",
                    null,
                    "version:7",
                    "digest-2",
                    1,
                    "sha256:" + "c".repeat(64),
                    null,
                    null)),
            List.of("{\"commandId\":\"block\",\"schemaVersion\":1}"),
            "genrev-1",
            false,
            null,
            LocalDateTime.parse("2026-04-14T12:00:00"),
            CANONICAL_TENANT_ID,
            UUID.fromString("82345678-1234-4234-8234-123456789abc"),
            "opaque-release-reference-from-owner",
            1,
            List.of(
                new PublishedArtifactDigest(
                    "logo.png",
                    "branding-image",
                    "artifacts/sha256/" + "b".repeat(64),
                    "sha256:" + "b".repeat(64),
                    "image/png",
                    1)));
    var mapped = GameDesignLaunchReadProjectionMapper.toProto(source);

    assertEquals(11L, mapped.getId());
    assertEquals("abc123", mapped.getManifestHash());
    assertEquals("genrev-1", mapped.getGenerationConfigRevision());
    assertEquals(2, mapped.getRequiredManifestAssetKeysCount());
    assertEquals("opaque-release-reference-from-owner", mapped.getPublishedReleaseBundleRef());
    assertEquals(CANONICAL_TENANT_ID.toString(), mapped.getCanonicalTenantId());
    assertEquals("82345678-1234-4234-8234-123456789abc", mapped.getCanonicalVersionId());
    assertEquals(1, mapped.getManifestSchemaVersion());
    assertEquals(1, mapped.getArtifactDigestsCount());
    assertEquals("logo.png", mapped.getArtifactDigests(0).getUsageKey());
    assertEquals(
        List.of("{\"commandId\":\"block\",\"schemaVersion\":1}"),
        mapped.getCommandDefinitionsList());
    assertEquals(2, mapped.getParticipantDigestsCount());
    assertFalse(mapped.getParticipantDigests(0).hasAbilitySchemaDigest());
    assertTrue(mapped.getParticipantDigests(1).hasAbilitySchemaDigest());
    assertEquals(
        "sha256:" + "c".repeat(64), mapped.getParticipantDigests(1).getAbilitySchemaDigest());
    assertEquals("", mapped.getWorkflowFamily());
    assertEquals("", mapped.getWorkflowStatus());
    assertEquals("", mapped.getWorkflowRunId());
  }

  @Test
  void getPublishedScriptPatchVersionReturnsPublicationReadModel() {
    Mockito.when(versionService.getPublishedScriptPatchVersion("tenant-1", 7L, "patch-1"))
        .thenReturn(
            new VersionDto(
                9L,
                "tenant-1",
                3,
                VersionLifecycleState.PUBLISHED,
                2L,
                "patch-1",
                7L,
                true,
                "notes",
                LocalDateTime.parse("2026-04-14T11:00:00"),
                LocalDateTime.parse("2026-04-14T12:00:00")));
    Mockito.when(
            versionService.getDesignControlPlaneDigestForScriptPatch("tenant-1", 7L, "patch-1"))
        .thenReturn(
            new DesignControlPlaneDigestDto(
                "tenant-1", "patch-1", "script-patch:patch-1", "digest-1", 1));
    AtomicReference<GetPublishedScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getPublishedScriptPatchVersion(
          GetPublishedScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setScriptPatchVersion("patch-1")
              .setBaseVersionId(7L)
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals("patch-1", ref.get().getScriptPatch().getScriptPatchVersion());
    assertEquals(9L, ref.get().getScriptPatch().getVersionId());
    assertEquals(7L, ref.get().getScriptPatch().getBaseVersionId());
    assertEquals("digest-1", ref.get().getScriptPatch().getControlPlaneDigest());
  }

  @Test
  void getPublishedScriptPatchVersionRejectsMissingBaseScope() {
    AtomicReference<GetPublishedScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getPublishedScriptPatchVersion(
          GetPublishedScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setScriptPatchVersion("patch-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verify(versionService, Mockito.never())
        .getPublishedScriptPatchVersion(
            Mockito.anyString(), Mockito.anyLong(), Mockito.anyString());
  }

  @Test
  void publishVersionRequiresPublishRequestId() {
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(
          PublishVersionRequest.newBuilder().setTenantId("tenant-1").setNotes("notes").build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
  }

  @Test
  void publishVersionRejectsPartialSelectedSourceIdentity() {
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(
          PublishVersionRequest.newBuilder()
              .setTenantId(CANONICAL_TENANT_ID.toString())
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .setVersionId(CANONICAL_VERSION_ID.toString())
              .build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(versionService);
  }

  @Test
  void publishVersionMapsMissingOwnerAuthorizationToExplicitDenial() throws Exception {
    Mockito.when(versionService.publishVersion(selectedIntent("publish-request-1")))
        .thenThrow(
            new IllegalStateException(
                "PUBLICATION_AUTHORIZATION_UNAVAILABLE: exact current authorization required"));
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("publish-request-1"), observerFor(ref));
    }

    assertEquals("PUBLICATION_AUTHORIZATION_UNAVAILABLE", ref.get().getError().getCode());
  }

  @Test
  void publishVersionLegacyShapeOnlyUsesRetainedTerminalReplay() throws Exception {
    Mockito.when(versionService.replayLegacyFullVersion("tenant-1", "notes", "legacy-1"))
        .thenReturn(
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
                LocalDateTime.now()));
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(
          PublishVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setNotes("notes")
              .setPublishRequestId("legacy-1")
              .build(),
          observerFor(ref));
    }

    assertEquals(10L, ref.get().getVersionId());
    Mockito.verify(versionService).replayLegacyFullVersion("tenant-1", "notes", "legacy-1");
    Mockito.verify(versionService, Mockito.never())
        .publishVersion(Mockito.any(PublishIntent.class));
  }

  @Test
  void publishVersionMapsFreshLegacyPublicationGuardToExplicitDenial() throws Exception {
    Mockito.when(versionService.replayLegacyFullVersion("tenant-1", "notes", "fresh-1"))
        .thenThrow(
            new VersionPublishCommandServiceImpl.FullVersionPublicationUnavailableException());
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(
          PublishVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setNotes("notes")
              .setPublishRequestId("fresh-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("FULL_VERSION_PUBLICATION_UNAVAILABLE", ref.get().getError().getCode());
    Mockito.verify(versionService).replayLegacyFullVersion("tenant-1", "notes", "fresh-1");
  }

  @Test
  void publishVersionMapsKnownPublishAttemptStateFailures() throws Exception {
    Mockito.when(versionService.publishVersion(selectedIntent("publish-request-1")))
        .thenThrow(
            new IllegalStateException(
                "PUBLISH_ATTEMPT_SCOPE_MISMATCH: referenced version evidence does not match"));
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("publish-request-1"), observerFor(ref));
    }

    assertEquals("PUBLISH_ATTEMPT_SCOPE_MISMATCH", ref.get().getError().getCode());
  }

  @Test
  void publishVersionMapsTemporalKnownGateFailureCode() throws Exception {
    PublishGateFailureException gateFailure =
        (PublishGateFailureException)
            TemporalVersionPublishOrchestrator.failureForSnapshot(
                new PublishWorkflowSnapshot(
                    0L,
                    0,
                    "publish:tenant-1:publish-request:publish-request-1",
                    "FAILED",
                    PublishGateFailureCode.PARTICIPANT_SET_MISMATCH.name(),
                    "participant set mismatch"));
    Mockito.when(versionService.publishVersion(selectedIntent("publish-request-1")))
        .thenThrow(gateFailure);
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("publish-request-1"), observerFor(ref));
    }

    assertEquals("PARTICIPANT_SET_MISMATCH", ref.get().getError().getCode());
  }

  @Test
  void publishVersionMapsKnownIllegalArgumentPublishAttemptCode() throws Exception {
    Mockito.when(versionService.publishVersion(selectedIntent("publish-request-1")))
        .thenThrow(
            new IllegalArgumentException(
                "PUBLISH_ATTEMPT_IDENTITY_CONFLICT: publish workflow does not match request"));
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("publish-request-1"), observerFor(ref));
    }

    assertEquals("PUBLISH_ATTEMPT_IDENTITY_CONFLICT", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionMapsKnownPublishAttemptStateFailures() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(new IllegalStateException("PUBLISH_ATTEMPT_INCONSISTENT: finalization pending"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("PUBLISH_ATTEMPT_INCONSISTENT", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionRejectsNonPositiveBaseVersionBeforeServiceCall() throws Exception {
    for (long baseVersionId : List.of(0L, -1L)) {
      AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

      try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
        service.publishScriptPatchVersion(
            PublishScriptPatchVersionRequest.newBuilder()
                .setTenantId("tenant-1")
                .setBaseVersionId(baseVersionId)
                .setScriptPatchVersion("patch-1")
                .setNotes("notes")
                .setPublishRequestId("publish-request-1")
                .build(),
            observerFor(ref));
      }

      assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
      Mockito.verifyNoInteractions(versionService);
    }
  }

  @Test
  void publishScriptPatchVersionMapsPendingReconciliationToStableCode() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(
            new VersionPublishCommandServiceImpl.PendingReconciliationException(
                "release evidence needs readback"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("PUBLISH_ATTEMPT_PENDING_RECONCILIATION_REQUIRED", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionMapsScriptPatchIdentityConflict() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(
            new IllegalArgumentException(
                "PUBLISH_SCRIPT_PATCH_IDENTITY_CONFLICT: artifact belongs to another request"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("PUBLISH_SCRIPT_PATCH_IDENTITY_CONFLICT", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionMapsUnknownIllegalArgumentToInvalidArgument() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(new IllegalArgumentException("invalid patch request"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
  }

  @Test
  void publishVersionKeepsUnknownIllegalStateFailuresInternal() throws Exception {
    Mockito.when(versionService.publishVersion(selectedIntent("publish-request-1")))
        .thenThrow(new IllegalStateException("unexpected internal state"));
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("publish-request-1"), observerFor(ref));
    }

    assertEquals("INTERNAL", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionKeepsUnknownIllegalStateFailuresInternal() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(new IllegalStateException("unexpected internal state"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("INTERNAL", ref.get().getError().getCode());
  }

  @Test
  void publishScriptPatchVersionMapsReplayedFailureCodeAndMessage() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(
            new ScriptPatchPublishFailureException(
                "LEGACY_REQUEST_IDENTITY_UNAVAILABLE", "stored identity cannot be replayed"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("LEGACY_REQUEST_IDENTITY_UNAVAILABLE", ref.get().getError().getCode());
    assertEquals("stored identity cannot be replayed", ref.get().getError().getMessage());
  }

  @Test
  void publishScriptPatchVersionMapsManifestUnavailableToStableApplicationError() throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(
            new ScriptPatchPublishFailureException(
                "SCRIPT_PATCH_MANIFEST_UNAVAILABLE",
                "owner-verified affected-script manifest is unavailable"));
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("SCRIPT_PATCH_MANIFEST_UNAVAILABLE", ref.get().getError().getCode());
    assertEquals(
        "owner-verified affected-script manifest is unavailable",
        ref.get().getError().getMessage());
  }

  @Test
  void publishVersionMapsPendingReconciliationToStableApplicationError() throws Exception {
    Mockito.when(versionService.publishVersion(selectedIntent("request-1")))
        .thenThrow(new PublishAttemptPendingReconciliationException());
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(selectedPublishRequest("request-1"), observerFor(ref));
    }

    assertEquals(
        PublishAttemptPendingReconciliationException.ERROR_CODE, ref.get().getError().getCode());
    assertEquals(
        PublishAttemptPendingReconciliationException.SAFE_MESSAGE,
        ref.get().getError().getMessage());
  }

  @Test
  void publishVersionMapsOwnerProofRefusalToStableApplicationError() throws Exception {
    MutationOwnerProofUnavailableException refusal =
        new MutationOwnerProofUnavailableException(
            "FULL_VERSION_PUBLICATION_UNAVAILABLE",
            "fresh and pending full-version publication require a production Draft association");
    Mockito.when(versionService.replayLegacyFullVersion("tenant-1", "notes", "request-1"))
        .thenThrow(refusal);
    AtomicReference<PublishVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishVersion(
          PublishVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setNotes("notes")
              .setPublishRequestId("request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("FULL_VERSION_PUBLICATION_UNAVAILABLE", ref.get().getError().getCode());
    assertEquals(refusal.getMessage(), ref.get().getError().getMessage());
  }

  @Test
  void publishScriptPatchVersionMapsPendingReconciliationToStableApplicationError()
      throws Exception {
    Mockito.when(
            versionService.publishScriptPatchVersion(
                "tenant-1", 7L, "patch-1", "notes", "publish-request-1"))
        .thenThrow(new PublishAttemptPendingReconciliationException());
    AtomicReference<PublishScriptPatchVersionResponse> ref = new AtomicReference<>();

    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishScriptPatchVersion(
          PublishScriptPatchVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .setNotes("notes")
              .setPublishRequestId("publish-request-1")
              .build(),
          observerFor(ref));
    }

    assertEquals(
        PublishAttemptPendingReconciliationException.ERROR_CODE, ref.get().getError().getCode());
    assertEquals(
        PublishAttemptPendingReconciliationException.SAFE_MESSAGE,
        ref.get().getError().getMessage());
  }

  @Test
  void uploadPluginBundleReturnsPublicationId() {
    Mockito.when(
            versionService.uploadPluginBundle(
                Mockito.eq("tenant-1"), Mockito.any(byte[].class), Mockito.eq("notes")))
        .thenReturn(
            new PublishedPluginVersionDto(
                14L,
                "tenant-1",
                "plugin-1",
                "plugin-v1",
                7L,
                VersionLifecycleState.SIGNATURE_VERIFIED,
                "ability-1",
                "bundle-1",
                1,
                "",
                "",
                "signer-1",
                false,
                "UNSPECIFIED",
                "notes",
                "",
                LocalDateTime.parse("2026-04-22T12:00:00")));

    AtomicReference<UploadPluginBundleResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.uploadPluginBundle(
          UploadPluginBundleRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBundleBytes(com.google.protobuf.ByteString.copyFrom(new byte[] {1, 2, 3}))
              .setNotes("notes")
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(14L, ref.get().getPublicationId());
  }

  @Test
  void publishPluginVersionReturnsPublicationId() {
    Mockito.when(
            versionService.publishPluginVersion(
                "tenant-1",
                "plugin-1",
                "plugin-v1",
                7L,
                "ability-1",
                "bundle-1",
                1,
                "dist-hash",
                "dist-path",
                "signer-1",
                false,
                "ALLOWED",
                "notes"))
        .thenReturn(
            new PublishedPluginVersionDto(
                15L,
                "tenant-1",
                "plugin-1",
                "plugin-v1",
                7L,
                VersionLifecycleState.PUBLISHED,
                "ability-1",
                "bundle-1",
                1,
                "dist-hash",
                "dist-path",
                "signer-1",
                false,
                "ALLOWED",
                "notes",
                "",
                LocalDateTime.parse("2026-04-22T12:00:00")));

    AtomicReference<PublishPluginVersionResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishPluginVersion(
          PublishPluginVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPluginVersionId("plugin-v1")
              .setBaseVersionId(7L)
              .setAbilitySchemaDigest("ability-1")
              .setBundleDigest("bundle-1")
              .setManifestSchemaVersion(1)
              .setDistributionManifestHash("dist-hash")
              .setDistributionManifestPath("dist-path")
              .setSignerKeyId("signer-1")
              .setComponentPolicyDecision(
                  PluginComponentPolicyDecision.PLUGIN_COMPONENT_POLICY_DECISION_ALLOWED)
              .setNotes("notes")
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(15L, ref.get().getPublicationId());
  }

  @Test
  void publishPluginVersionMapsImmutableTerminalConflictToTypedError() {
    Mockito.doThrow(
            new IllegalArgumentException(
                "PLUGIN_VERSION_IMMUTABLE: terminal plugin version cannot be republished; create a"
                    + " new plugin version"))
        .when(versionService)
        .publishPluginVersion(
            "tenant-1",
            "plugin-1",
            "plugin-v1",
            7L,
            "ability-1",
            "bundle-1",
            1,
            "dist-hash",
            "dist-path",
            "signer-1",
            false,
            "ALLOWED",
            "notes");

    AtomicReference<PublishPluginVersionResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.publishPluginVersion(
          PublishPluginVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPluginVersionId("plugin-v1")
              .setBaseVersionId(7L)
              .setAbilitySchemaDigest("ability-1")
              .setBundleDigest("bundle-1")
              .setManifestSchemaVersion(1)
              .setDistributionManifestHash("dist-hash")
              .setDistributionManifestPath("dist-path")
              .setSignerKeyId("signer-1")
              .setComponentPolicyDecision(
                  PluginComponentPolicyDecision.PLUGIN_COMPONENT_POLICY_DECISION_ALLOWED)
              .setNotes("notes")
              .build(),
          observerFor(ref));
    }

    assertEquals("PLUGIN_VERSION_IMMUTABLE", ref.get().getError().getCode());
  }

  @Test
  void getPublishedPluginVersionReturnsPublicationReadModel() {
    Mockito.when(versionService.getPublishedPluginVersion("tenant-1", "plugin-1", "plugin-v1"))
        .thenReturn(
            new PublishedPluginVersionDto(
                15L,
                "tenant-1",
                "plugin-1",
                "plugin-v1",
                7L,
                VersionLifecycleState.PUBLISHED,
                "ability-1",
                "bundle-1",
                1,
                "dist-hash",
                "dist-path",
                "signer-1",
                false,
                "ALLOWED",
                "notes",
                "",
                LocalDateTime.parse("2026-04-22T12:00:00")));

    AtomicReference<GetPublishedPluginVersionResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getPublishedPluginVersion(
          GetPublishedPluginVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPluginVersionId("plugin-v1")
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals("plugin-1", ref.get().getPluginVersion().getPluginId());
    assertEquals("plugin-v1", ref.get().getPluginVersion().getPluginVersionId());
    assertEquals(7L, ref.get().getPluginVersion().getBaseVersionId());
    assertEquals("ability-1", ref.get().getPluginVersion().getAbilitySchemaDigest());
    assertEquals("signer-1", ref.get().getPluginVersion().getSignerKeyId());
    assertEquals(
        PluginComponentPolicyDecision.PLUGIN_COMPONENT_POLICY_DECISION_ALLOWED,
        ref.get().getPluginVersion().getComponentPolicyDecision());
  }

  @Test
  void getPublishedPluginVersionReturnsHistoricalTerminalStates() {
    for (VersionLifecycleState state :
        List.of(VersionLifecycleState.SUPERSEDED, VersionLifecycleState.REVOKED_DESIGN)) {
      Mockito.when(versionService.getPublishedPluginVersion("tenant-1", "plugin-1", "plugin-v1"))
          .thenReturn(
              new PublishedPluginVersionDto(
                  15L,
                  "tenant-1",
                  "plugin-1",
                  "plugin-v1",
                  7L,
                  state,
                  "ability-1",
                  "bundle-1",
                  1,
                  "dist-hash",
                  "dist-path",
                  "signer-1",
                  false,
                  "ALLOWED",
                  "notes",
                  "reason",
                  LocalDateTime.parse("2026-04-22T12:00:00")));

      AtomicReference<GetPublishedPluginVersionResponse> ref = new AtomicReference<>();
      try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
        service.getPublishedPluginVersion(
            GetPublishedPluginVersionRequest.newBuilder()
                .setTenantId("tenant-1")
                .setPluginId("plugin-1")
                .setPluginVersionId("plugin-v1")
                .build(),
            observerFor(ref));
      }

      assertEquals("", ref.get().getError().getCode());
      assertEquals(
          state == VersionLifecycleState.SUPERSEDED
              ? net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                  .VERSION_LIFECYCLE_STATE_SUPERSEDED
              : net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                  .VERSION_LIFECYCLE_STATE_REVOKED_DESIGN,
          ref.get().getPluginVersion().getPublicationState());
    }
  }

  @Test
  void revokePluginVersionReturnsPublicationId() {
    Mockito.when(versionService.revokePluginVersion("tenant-1", "plugin-1", "plugin-v1", "reason"))
        .thenReturn(
            new PublishedPluginVersionDto(
                15L,
                "tenant-1",
                "plugin-1",
                "plugin-v1",
                7L,
                VersionLifecycleState.REVOKED_DESIGN,
                "ability-1",
                "bundle-1",
                1,
                "dist-hash",
                "dist-path",
                "signer-1",
                false,
                "ALLOWED",
                "notes",
                "reason",
                LocalDateTime.parse("2026-04-22T12:00:00")));

    AtomicReference<RevokePluginVersionResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.revokePluginVersion(
          RevokePluginVersionRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPluginVersionId("plugin-v1")
              .setReason("reason")
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(15L, ref.get().getPublicationId());
  }

  @Test
  void listPluginVersionStatusesReturnsFilteredPublicationRows() {
    Mockito.when(
            versionService.listPublishedPluginVersions(
                Mockito.eq("tenant-1"),
                Mockito.eq("plugin-1"),
                Mockito.eq(VersionLifecycleState.PUBLISHED),
                Mockito.eq(LocalDateTime.parse("2026-04-20T10:00:00")),
                Mockito.eq(LocalDateTime.parse("2026-04-22T10:00:00")),
                Mockito.eq(25)))
        .thenReturn(
            List.of(
                new PublishedPluginVersionDto(
                    15L,
                    "tenant-1",
                    "plugin-1",
                    "plugin-v2",
                    7L,
                    VersionLifecycleState.PUBLISHED,
                    "ability-2",
                    "bundle-2",
                    1,
                    "dist-hash-2",
                    "dist-path-2",
                    "signer-2",
                    false,
                    "REPORT_ONLY",
                    "notes",
                    "",
                    LocalDateTime.parse("2026-04-22T09:00:00")),
                new PublishedPluginVersionDto(
                    14L,
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    7L,
                    VersionLifecycleState.PUBLISHED,
                    "ability-1",
                    "bundle-1",
                    1,
                    "",
                    "",
                    "signer-1",
                    true,
                    "ALLOWED",
                    "",
                    "signer_revoked",
                    LocalDateTime.parse("2026-04-21T09:00:00"))));

    AtomicReference<ListPluginVersionStatusesResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.listPluginVersionStatuses(
          ListPluginVersionStatusesRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPublicationState(
                  net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                      .VERSION_LIFECYCLE_STATE_PUBLISHED)
              .setChangedAfterMs(
                  LocalDateTime.parse("2026-04-20T10:00:00")
                      .toInstant(java.time.ZoneOffset.UTC)
                      .toEpochMilli())
              .setChangedBeforeMs(
                  LocalDateTime.parse("2026-04-22T10:00:00")
                      .toInstant(java.time.ZoneOffset.UTC)
                      .toEpochMilli())
              .setLimit(25)
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(2, ref.get().getPluginVersionsCount());
    assertEquals("plugin-v2", ref.get().getPluginVersions(0).getPluginVersionId());
    assertEquals(
        PluginComponentPolicyDecision.PLUGIN_COMPONENT_POLICY_DECISION_REPORT_ONLY,
        ref.get().getPluginVersions(0).getComponentPolicyDecision());
    assertEquals("plugin-v1", ref.get().getPluginVersions(1).getPluginVersionId());
    assertEquals(true, ref.get().getPluginVersions(1).getSignerRevoked());
  }

  @Test
  void listPluginVersionStatusEventsReturnsFilteredEventRows() {
    Mockito.when(
            versionService.listPluginVersionStatusEvents(
                Mockito.eq("tenant-1"),
                Mockito.eq("plugin-1"),
                Mockito.eq("plugin-v1"),
                Mockito.eq(VersionLifecycleState.PUBLISHED),
                Mockito.eq(LocalDateTime.parse("2026-04-20T10:00:00")),
                Mockito.eq(LocalDateTime.parse("2026-04-22T10:00:00")),
                Mockito.eq(25)))
        .thenReturn(
            List.of(
                new PluginVersionStatusEventDto(
                    "ppse-1",
                    "tenant-1",
                    "plugin-1",
                    "plugin-v1",
                    VersionLifecycleState.SIGNATURE_VERIFIED,
                    VersionLifecycleState.PUBLISHED,
                    "published",
                    java.time.Instant.parse("2026-04-22T09:00:00Z"))));

    AtomicReference<ListPluginVersionStatusEventsResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.listPluginVersionStatusEvents(
          ListPluginVersionStatusEventsRequest.newBuilder()
              .setTenantId("tenant-1")
              .setPluginId("plugin-1")
              .setPluginVersionId("plugin-v1")
              .setPublicationState(
                  net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                      .VERSION_LIFECYCLE_STATE_PUBLISHED)
              .setChangedAfterMs(
                  LocalDateTime.parse("2026-04-20T10:00:00")
                      .toInstant(java.time.ZoneOffset.UTC)
                      .toEpochMilli())
              .setChangedBeforeMs(
                  LocalDateTime.parse("2026-04-22T10:00:00")
                      .toInstant(java.time.ZoneOffset.UTC)
                      .toEpochMilli())
              .setLimit(25)
              .build(),
          observerFor(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(1, ref.get().getEventsCount());
    assertEquals("ppse-1", ref.get().getEvents(0).getEventId());
    assertEquals(
        net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
            .VERSION_LIFECYCLE_STATE_PUBLISHED,
        ref.get().getEvents(0).getNewPublicationState());
  }

  @ParameterizedTest
  @CsvSource({
    "game-session-service, test",
    "world-management-service, test",
    "automation-scripting-service, test",
    "game-session-service, wrong-namespace"
  })
  void getPublishedReleaseBundleDeniesCandidateBeforeOwnerRead(
      String serviceName, String peerNamespace) {
    AtomicReference<GetPublishedReleaseBundleResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        serviceName,
        peerNamespace,
        () ->
            service.getPublishedReleaseBundle(
                GetPublishedReleaseBundleRequest.newBuilder()
                    .setTenantId("tenant-1")
                    .setVersionId(7L)
                    .build(),
                observerFor(ref)));

    assertEquals("PERMISSION_DENIED", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(versionService);
  }

  @Test
  void getCompleteLaunchBindingDeniesCandidateBeforeOwnerRead() {
    StreamObserver<net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse> observer =
        Mockito.mock();
    underLaunchPeer(
        "game-session-service",
        () ->
            service.getCompleteLaunchBinding(
                net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest.newBuilder()
                    .setRequestId("12345678-1234-4234-8234-123456789abc")
                    .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
                    .setWorldSlug("world")
                    .setControlPlaneRequestId("request-1")
                    .setExpectedRequestDigest("request-digest")
                    .setExpectedResultDigest("result-digest")
                    .build(),
                observer));

    assertCompleteBindingPermissionDenied(observer);
    Mockito.verifyNoInteractions(completeLaunchBindingService);
  }

  @Test
  void resolveLaunchDescriptorRejectsUnboundLegacyRequestBeforeOwnerRead() {
    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service",
        () ->
            service.resolveLaunchDescriptor(
                ResolveLaunchDescriptorRequest.newBuilder()
                    .setCanonicalTenantId("67d7b75b-42d1-4ac6-9572-684c5e633cda")
                    .setGameTemplateId(9L)
                    .setControlPlaneRequestId("cp-legacy")
                    .build(),
                observerFor(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(launchDescriptorService);
  }

  @Test
  void resolveLaunchDescriptorRejectsNonCanonicalTenantUuidBeforeOwnerRead() {
    var request =
        resolveRequest("cp-invalid-uuid").toBuilder().setCanonicalTenantId("not-a-uuid").build();
    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service", () -> service.resolveLaunchDescriptor(request, observerFor(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(launchDescriptorService);
  }

  @Test
  void createTemplateRemapSetReturnsCreatedSet() {
    Mockito.when(
            templateRemapSetService.createTemplateRemapSet(
                Mockito.eq("tenant-1"),
                Mockito.eq(7L),
                Mockito.eq(8L),
                Mockito.eq("cutover prep"),
                Mockito.anyList()))
        .thenReturn(sampleRemapSetDto(TemplateRemapSetStatus.DRAFT, null, null));

    AtomicReference<CreateTemplateRemapSetResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.createTemplateRemapSet(
          CreateTemplateRemapSetRequest.newBuilder()
              .setTenantId("tenant-1")
              .setSourceVersionId(7L)
              .setTargetVersionId(8L)
              .setCreatedReason("cutover prep")
              .addRemapEntries(
                  net.firedevops.firemud.gamedesign.v1.TemplateRemapEntry.newBuilder()
                      .setMappingDomain("ENTITY")
                      .setMappingType("CLASS_ASSIGNMENT")
                      .setSourceTemplateKey("class:warrior")
                      .setTargetTemplateKey("class:guardian")
                      .build())
              .build(),
          new GenericObserver<>(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals("remap-1", ref.get().getRemapSet().getRemapSetId());
    assertEquals(1, ref.get().getRemapSet().getRemapEntriesCount());
  }

  @Test
  void approveTemplateRemapSetReturnsApprovedSet() {
    Mockito.when(
            templateRemapSetService.approveTemplateRemapSet(
                "tenant-1", "remap-1", "validated for cutover"))
        .thenReturn(
            sampleRemapSetDto(
                TemplateRemapSetStatus.APPROVED,
                "validated for cutover",
                LocalDateTime.parse("2026-04-20T10:15:00")));

    AtomicReference<ApproveTemplateRemapSetResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.approveTemplateRemapSet(
          ApproveTemplateRemapSetRequest.newBuilder()
              .setTenantId("tenant-1")
              .setRemapSetId("remap-1")
              .setApprovalReason("validated for cutover")
              .build(),
          new GenericObserver<>(ref));
    }

    assertEquals("", ref.get().getError().getCode());
    assertEquals(
        net.firedevops.firemud.gamedesign.v1.TemplateRemapSetStatus
            .TEMPLATE_REMAP_SET_STATUS_APPROVED,
        ref.get().getRemapSet().getStatus());
  }

  @Test
  void getTemplateRemapSetReturnsNotFound() {
    Mockito.when(templateRemapSetService.getTemplateRemapSet("tenant-1", "remap-missing"))
        .thenThrow(new IllegalArgumentException("NOT_FOUND: template remap set not found"));

    AtomicReference<GetTemplateRemapSetResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getTemplateRemapSet(
          GetTemplateRemapSetRequest.newBuilder()
              .setTenantId("tenant-1")
              .setRemapSetId("remap-missing")
              .build(),
          new GenericObserver<>(ref));
    }

    assertEquals("NOT_FOUND", ref.get().getError().getCode());
  }

  @Test
  void launchReadProjectionMapperReturnsCanonicalStateSnapshot() {
    var mapped =
        GameDesignLaunchReadProjectionMapper.toProto(
            new VersionStateDto(
                "tenant-1",
                7L,
                VersionLifecycleState.PUBLISHED,
                17L,
                LocalDateTime.parse("2026-04-15T12:00:00")));

    assertEquals(17L, mapped.getVersionStateEpoch());
    assertEquals(
        net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
            .VERSION_LIFECYCLE_STATE_PUBLISHED,
        mapped.getVersionState());
  }

  @Test
  void compareAndSetVersionStateMapsOwnerProofRefusal() {
    Mockito.when(
            versionService.compareAndSetVersionState(
                "tenant-1", 7L, 17L, VersionLifecycleState.RETIRED, "retire"))
        .thenThrow(
            new MutationOwnerProofUnavailableException(
                "VERSION_STATE_MUTATION_UNAVAILABLE",
                "Canonical lifecycle transition and owner proof are unavailable"));

    AtomicReference<CompareAndSetVersionStateResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.compareAndSetVersionState(
          CompareAndSetVersionStateRequest.newBuilder()
              .setTenantId("tenant-1")
              .setVersionId(7L)
              .setExpectedVersionStateEpoch(17L)
              .setNewState(
                  net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                      .VERSION_LIFECYCLE_STATE_RETIRED)
              .setReason("retire")
              .build(),
          observerFor(ref));
    }

    assertEquals("VERSION_STATE_MUTATION_UNAVAILABLE", ref.get().getError().getCode());
    assertEquals(
        "VERSION_STATE_MUTATION_UNAVAILABLE: Canonical lifecycle transition and owner proof are"
            + " unavailable",
        ref.get().getError().getMessage());
  }

  @Test
  void getDesignControlPlaneDigestReturnsCanonicalDigest() {
    Mockito.when(versionService.getDesignControlPlaneDigest("tenant-1", 7L))
        .thenReturn(new DesignControlPlaneDigestDto("tenant-1", "7", "version:7", "digest-1", 1));

    AtomicReference<GetDesignControlPlaneDigestResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getDesignControlPlaneDigest(
          GetDesignControlPlaneDigestRequest.newBuilder()
              .setTenantId("tenant-1")
              .setVersionId(7L)
              .build(),
          new StreamObserver<>() {
            @Override
            public void onNext(GetDesignControlPlaneDigestResponse value) {
              ref.set(value);
            }

            @Override
            public void onError(Throwable t) {
              throw new AssertionError(t);
            }

            @Override
            public void onCompleted() {}
          });
    }

    assertEquals("digest-1", ref.get().getDigest().getContentDigest());
  }

  @Test
  void getDesignControlPlaneDigestRejectsScriptPatchWithoutBaseScope() {
    AtomicReference<GetDesignControlPlaneDigestResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getDesignControlPlaneDigest(
          GetDesignControlPlaneDigestRequest.newBuilder()
              .setTenantId("tenant-1")
              .setScriptPatchVersion("patch-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verify(versionService, Mockito.never())
        .getDesignControlPlaneDigestForScriptPatch(
            Mockito.anyString(), Mockito.anyLong(), Mockito.anyString());
  }

  @Test
  void getDesignControlPlaneDigestReturnsNotFoundForMissingScriptPatchScope() {
    Mockito.when(
            versionService.getDesignControlPlaneDigestForScriptPatch("tenant-1", 7L, "patch-1"))
        .thenThrow(new IllegalArgumentException("script patch version scope not found"));

    AtomicReference<GetDesignControlPlaneDigestResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getDesignControlPlaneDigest(
          GetDesignControlPlaneDigestRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("NOT_FOUND", ref.get().getError().getCode());
  }

  @Test
  void getDesignControlPlaneDigestKeepsAmbiguousScriptPatchScopeInvalidArgument() {
    Mockito.when(
            versionService.getDesignControlPlaneDigestForScriptPatch("tenant-1", 7L, "patch-1"))
        .thenThrow(new IllegalArgumentException("script patch version scope is ambiguous"));

    AtomicReference<GetDesignControlPlaneDigestResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.getDesignControlPlaneDigest(
          GetDesignControlPlaneDigestRequest.newBuilder()
              .setTenantId("tenant-1")
              .setBaseVersionId(7L)
              .setScriptPatchVersion("patch-1")
              .build(),
          observerFor(ref));
    }

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
  }

  @Test
  void launchReadProjectionMapperReturnsArtifactProof() {
    var mapped =
        GameDesignLaunchReadProjectionMapper.toProto(
            new net.firedevops.firemud.gamedesign.dto.VersionAssetArtifactStateDto(
                "tenant-1",
                7L,
                8,
                "PUBLISHED",
                2L,
                "hash-1",
                "workflow-1",
                null,
                null,
                LocalDateTime.parse("2026-04-14T12:00:00"),
                List.of("logo.png", "manifest.json")));
    assertEquals("ARTIFACT_STATE_PUBLISHED", mapped.getArtifactState().name());
    assertEquals(8, mapped.getExportedVersionNumber());
    assertEquals("hash-1", mapped.getManifestHash());
    assertEquals(2, mapped.getExportedManifestAssetKeysCount());
  }

  @Test
  void tombstoneVersionAssetsReturnsStructuredStateTransition() {
    Mockito.when(versionAssetArtifactService.tombstoneVersionAssets("tenant-1", 7L, 3L, "wf-1"))
        .thenReturn(
            new net.firedevops.firemud.gamedesign.dto.VersionAssetArtifactStateDto(
                "tenant-1",
                7L,
                8,
                "TOMBSTONED",
                4L,
                "hash-1",
                "wf-1",
                null,
                null,
                LocalDateTime.parse("2026-04-14T12:00:00"),
                List.of("manifest.json")));

    AtomicReference<TombstoneVersionAssetsResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.tombstoneVersionAssets(
          TombstoneVersionAssetsRequest.newBuilder()
              .setTenantId("tenant-1")
              .setVersionId(7L)
              .setExpectedArtifactStateEpoch(3L)
              .setTombstoneWorkflowId("wf-1")
              .build(),
          new StreamObserver<>() {
            @Override
            public void onNext(TombstoneVersionAssetsResponse value) {
              ref.set(value);
            }

            @Override
            public void onError(Throwable t) {
              throw new AssertionError(t);
            }

            @Override
            public void onCompleted() {}
          });
    }

    assertEquals(
        "ARTIFACT_STATE_TOMBSTONED", ref.get().getArtifactState().getArtifactState().name());
    assertEquals("wf-1", ref.get().getArtifactState().getLastWorkflowId());
  }

  @Test
  void resolveLaunchDescriptorReturnsDeterministicDescriptor() {
    AuthoredWorldLaunchDescriptorEvidence.Request request = launchRequest("cp-1");
    AuthoredWorldLaunchDescriptorEvidence evidence = launchEvidence(request);
    Mockito.when(launchDescriptorService.resolveLaunchDescriptor(Mockito.any()))
        .thenReturn(launchDto(evidence));

    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service",
        () -> service.resolveLaunchDescriptor(resolveRequest("cp-1"), observerFor(ref)));

    assertEquals("ld-1", ref.get().getLaunchDescriptor().getLaunchDescriptorId());
    assertEquals("genrev-1", ref.get().getLaunchDescriptor().getGenerationConfigRevision());
    assertEquals(
        evidence.resultDigest(),
        ref.get().getLaunchDescriptor().getAuthoredWorldBinding().getResultDigest());
    Mockito.verify(launchDescriptorService).resolveLaunchDescriptor(request);
  }

  @Test
  void resolveLaunchDescriptorSurfacesTypedReleaseBundleNotFoundError() {
    Mockito.when(launchDescriptorService.resolveLaunchDescriptor(Mockito.any()))
        .thenThrow(
            new IllegalArgumentException(
                "RELEASE_BUNDLE_NOT_FOUND: no published release bundle for the resolved version"));

    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service",
        () -> service.resolveLaunchDescriptor(resolveRequest("cp-2"), observerFor(ref)));

    assertEquals("RELEASE_BUNDLE_NOT_FOUND", ref.get().getError().getCode());
  }

  @Test
  void resolveLaunchDescriptorSurfacesTypedRemapRequiredError() {
    Mockito.when(launchDescriptorService.resolveLaunchDescriptor(Mockito.any()))
        .thenThrow(
            new IllegalArgumentException(
                "LAUNCH_REMAP_REQUIRED: replacement-instance launch requires an approved"
                    + " remapSetId"));

    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service",
        () -> service.resolveLaunchDescriptor(resolveRequest("cp-3"), observerFor(ref)));

    assertEquals("LAUNCH_REMAP_REQUIRED", ref.get().getError().getCode());
  }

  @Test
  void resolveLaunchDescriptorRequiresWorkloadIdentityBeforeOwnerRead() {
    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    service.resolveLaunchDescriptor(resolveRequest("cp-no-peer"), observerFor(ref));

    assertEquals("PERMISSION_DENIED", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(launchDescriptorService);
  }

  @Test
  void getLaunchDescriptorReturnsExactBoundReadback() {
    AuthoredWorldLaunchDescriptorEvidence.Request request = launchRequest("cp-read");
    AuthoredWorldLaunchDescriptorEvidence evidence = launchEvidence(request);
    UUID readRequestId = UUID.fromString("32345678-1234-4234-8234-123456789abc");
    Mockito.when(
            launchDescriptorService.getLaunchDescriptor(
                readRequestId,
                CANONICAL_TENANT_ID,
                "silver-march",
                "cp-read",
                evidence.requestDigest(),
                evidence.resultDigest()))
        .thenReturn(launchDto(evidence));

    var readRequest =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId(readRequestId.toString())
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-read")
            .setExpectedRequestDigest(evidence.requestDigest())
            .setExpectedResultDigest(evidence.resultDigest())
            .build();
    AtomicReference<GetLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "world-management-service",
        () -> service.getLaunchDescriptor(readRequest, observerFor(ref)));

    assertEquals(readRequestId.toString(), ref.get().getRequestId());
    assertEquals("ld-1", ref.get().getLaunchDescriptor().getLaunchDescriptorId());
    assertEquals(
        evidence.resultDigest(),
        ref.get().getLaunchDescriptor().getAuthoredWorldBinding().getResultDigest());
    Mockito.verify(launchDescriptorService)
        .getLaunchDescriptor(
            readRequestId,
            CANONICAL_TENANT_ID,
            "silver-march",
            "cp-read",
            evidence.requestDigest(),
            evidence.resultDigest());
  }

  @Test
  void sqlStateStorageClassifierRecognizesOnlyOutageStates() {
    for (String state : List.of("08006", "57P01", "57P02", "57P03")) {
      var failure = new java.sql.SQLException("fixture storage unavailable", state);
      assertTrue(GameDesignGrpcService.sqlStateStorageUnavailable(failure.getSQLState()), state);
    }
    for (String state : List.of("23514", "42000", "57014")) {
      var failure = new java.sql.SQLException("fixture non-outage error", state);
      assertFalse(GameDesignGrpcService.sqlStateStorageUnavailable(failure.getSQLState()), state);
    }
    assertFalse(GameDesignGrpcService.sqlStateStorageUnavailable(null));
  }

  @Test
  void completeLaunchBindingStorageClassifierPrefersWrappedSqlState() {
    for (String state : List.of("42000", "23514", "57P01")) {
      var sqlFailure = new java.sql.SQLException("fixture storage failure", state);
      for (RuntimeException wrapper :
          List.of(
              new org.springframework.transaction.CannotCreateTransactionException(
                  "fixture transaction", sqlFailure),
              new org.springframework.dao.DataAccessResourceFailureException(
                  "fixture resource", sqlFailure))) {
        assertEquals(
            state.equals("57P01"), GameDesignGrpcService.storageUnavailable(wrapper, true), state);
      }
    }
  }

  @Test
  void exactLaunchDescriptorReadOnlyRetriesSpecificStorageOutage() {
    List<RuntimeException> failures =
        List.of(
            new org.jooq.exception.DataAccessException(
                "private storage details", new java.sql.SQLException("connection lost", "08006")),
            new org.springframework.transaction.CannotCreateTransactionException(
                "private storage details",
                new org.springframework.dao.DataAccessResourceFailureException(
                    "data source unavailable")),
            new org.jooq.exception.DataAccessException(
                "private storage details", new java.sql.SQLException("server shutdown", "57P01")),
            new org.springframework.dao.DataAccessResourceFailureException(
                "private storage details", new java.sql.SQLException("query rejected", "23514")),
            new IllegalStateException("unexpected owner bug"));
    var request = launchRequest("cp-outage-read");
    var evidence = launchEvidence(request);
    UUID readId = UUID.fromString("32345678-1234-4234-8234-123456789abc");
    var readRequest =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId(readId.toString())
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-outage-read")
            .setExpectedRequestDigest(evidence.requestDigest())
            .setExpectedResultDigest(evidence.resultDigest())
            .build();

    Mockito.when(
            launchDescriptorService.getLaunchDescriptor(
                readId,
                CANONICAL_TENANT_ID,
                "silver-march",
                "cp-outage-read",
                evidence.requestDigest(),
                evidence.resultDigest()))
        .thenThrow(failures.toArray(RuntimeException[]::new))
        .thenReturn(launchDto(evidence));
    for (int i = 0; i < failures.size() + 1; i++) {
      AtomicReference<GetLaunchDescriptorResponse> response = new AtomicReference<>();
      AtomicReference<Throwable> error = new AtomicReference<>();
      underLaunchPeer(
          "world-management-service",
          () ->
              service.getLaunchDescriptor(
                  readRequest,
                  new StreamObserver<>() {
                    @Override
                    public void onNext(GetLaunchDescriptorResponse value) {
                      response.set(value);
                    }

                    @Override
                    public void onError(Throwable failure) {
                      error.set(failure);
                    }

                    @Override
                    public void onCompleted() {}
                  }));
      if (i < 3) {
        assertEquals(null, response.get());
        assertEquals(
            io.grpc.Status.Code.UNAVAILABLE, io.grpc.Status.fromThrowable(error.get()).getCode());
        assertEquals(
            "Launch descriptor storage is unavailable",
            io.grpc.Status.fromThrowable(error.get()).getDescription());
      } else if (i < failures.size()) {
        assertEquals(null, error.get());
        assertEquals("INTERNAL", response.get().getError().getCode());
      } else {
        assertEquals(null, error.get());
        assertEquals(
            evidence.resultDigest(),
            response.get().getLaunchDescriptor().getAuthoredWorldBinding().getResultDigest());
      }
    }
  }

  @Test
  void getLaunchDescriptorDistinguishesStorageOutageFromInternalErrors() {
    var evidence = launchEvidence(launchRequest("cp-read"));
    UUID requestId = UUID.fromString("32345678-1234-4234-8234-123456789abc");
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId(requestId.toString())
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-read")
            .setExpectedRequestDigest(evidence.requestDigest())
            .setExpectedResultDigest(evidence.resultDigest())
            .build();
    Mockito.when(
            launchDescriptorService.getLaunchDescriptor(
                requestId,
                CANONICAL_TENANT_ID,
                "silver-march",
                "cp-read",
                evidence.requestDigest(),
                evidence.resultDigest()))
        .thenThrow(
            new org.springframework.transaction.CannotCreateTransactionException(
                "Cannot open transaction", new java.sql.SQLException("Offline", "08006")))
        .thenThrow(
            new org.springframework.transaction.CannotCreateTransactionException(
                "Cannot open transaction", new java.sql.SQLException("Malformed SQL", "42000")))
        .thenThrow(
            new org.springframework.transaction.CannotCreateTransactionException(
                "Cannot open transaction", new java.sql.SQLException("Offline", "08006")));

    @SuppressWarnings("unchecked")
    StreamObserver<GetLaunchDescriptorResponse> outage = Mockito.mock(StreamObserver.class);
    var status = org.mockito.ArgumentCaptor.forClass(Throwable.class);
    underLaunchPeer("world-management-service", () -> service.getLaunchDescriptor(request, outage));
    Mockito.verify(outage).onError(status.capture());
    Mockito.verifyNoMoreInteractions(outage);
    var transportStatus = io.grpc.Status.fromThrowable(status.getValue());
    assertEquals(io.grpc.Status.Code.UNAVAILABLE, transportStatus.getCode());
    assertEquals("Launch descriptor storage is unavailable", transportStatus.getDescription());
    assertEquals(
        1.0, meterRegistry.get("grpc.app_error").tag("code", "UNAVAILABLE").counter().count());
    assertEquals(1, meterRegistry.find("grpc.app_error").counters().size());

    var internal = new AtomicReference<GetLaunchDescriptorResponse>();
    underLaunchPeer(
        "world-management-service",
        () -> service.getLaunchDescriptor(request, observerFor(internal)));
    assertEquals("INTERNAL", internal.get().getError().getCode());

    var otherCaller = new AtomicReference<GetLaunchDescriptorResponse>();
    underLaunchPeer(
        "game-session-service",
        () -> service.getLaunchDescriptor(request, observerFor(otherCaller)));
    assertEquals("INTERNAL", otherCaller.get().getError().getCode());
    assertEquals(
        1.0, meterRegistry.get("grpc.app_error").tag("code", "UNAVAILABLE").counter().count());
    assertEquals(
        2.0, meterRegistry.get("grpc.app_error").tag("code", "INTERNAL").counter().count());
    assertEquals(2, meterRegistry.find("grpc.app_error").counters().size());
  }

  @Test
  void resolveLaunchDescriptorRejectsUnknownFieldsBeforeOwnerRead() {
    var request =
        resolveRequest("cp-unknown").toBuilder()
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build();
    AtomicReference<ResolveLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service", () -> service.resolveLaunchDescriptor(request, observerFor(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(launchDescriptorService);
  }

  @Test
  void getLaunchDescriptorRejectsUnknownFieldsBeforeOwnerRead() {
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId("32345678-1234-4234-8234-123456789abc")
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-read")
            .setExpectedRequestDigest("sha256:" + "a".repeat(64))
            .setExpectedResultDigest("sha256:" + "b".repeat(64))
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build();
    AtomicReference<GetLaunchDescriptorResponse> ref = new AtomicReference<>();
    underLaunchPeer(
        "game-session-service", () -> service.getLaunchDescriptor(request, observerFor(ref)));

    assertEquals("INVALID_ARGUMENT", ref.get().getError().getCode());
    Mockito.verifyNoInteractions(launchDescriptorService);
  }

  @Test
  void completeLaunchBindingRejectsUnlistedPeerBeforeOwnerRead() {
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId("32345678-1234-4234-8234-123456789abc")
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-complete")
            .setExpectedRequestDigest("sha256:" + "a".repeat(64))
            .setExpectedResultDigest("sha256:" + "b".repeat(64))
            .build();
    StreamObserver<net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse> observer =
        Mockito.mock();
    underLaunchPeer(
        "automation-scripting-service", () -> service.getCompleteLaunchBinding(request, observer));

    assertCompleteBindingPermissionDenied(observer);
    Mockito.verifyNoInteractions(completeLaunchBindingService);
  }

  @Test
  void completeLaunchBindingDeniesCandidateBeforeRequestValidationOrOwnerRead() {
    var request =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId("32345678-1234-4234-8234-123456789abc")
            .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
            .setWorldSlug("silver-march")
            .setControlPlaneRequestId("cp-complete")
            .setExpectedRequestDigest("sha256:" + "a".repeat(64))
            .setExpectedResultDigest("sha256:" + "b".repeat(64))
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build();
    StreamObserver<net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse> observer =
        Mockito.mock();
    underLaunchPeer(
        "game-session-service", () -> service.getCompleteLaunchBinding(request, observer));

    assertCompleteBindingPermissionDenied(observer);
    Mockito.verifyNoInteractions(completeLaunchBindingService);
  }

  @Test
  void compareAndSetVersionStateSameStateNoOpReturnsCurrentStateWithoutUpdatedFlag() {
    Mockito.when(
            versionService.compareAndSetVersionState(
                "tenant-1", 7L, 17L, VersionLifecycleState.RETIRED, "retry"))
        .thenReturn(
            new VersionStateDto(
                "tenant-1",
                7L,
                VersionLifecycleState.RETIRED,
                17L,
                LocalDateTime.parse("2026-10-09T12:00:00")));

    AtomicReference<CompareAndSetVersionStateResponse> ref = new AtomicReference<>();
    try (MockedStatic<AdminRoleGuard> ignored = Mockito.mockStatic(AdminRoleGuard.class)) {
      service.compareAndSetVersionState(
          CompareAndSetVersionStateRequest.newBuilder()
              .setTenantId("tenant-1")
              .setVersionId(7L)
              .setExpectedVersionStateEpoch(17L)
              .setNewState(
                  net.firedevops.firemud.gamedesign.v1.VersionLifecycleState
                      .VERSION_LIFECYCLE_STATE_RETIRED)
              .setReason("retry")
              .build(),
          observerFor(ref));
    }

    assertFalse(ref.get().hasError());
    assertFalse(ref.get().getUpdated());
    assertEquals(
        net.firedevops.firemud.gamedesign.v1.VersionLifecycleState.VERSION_LIFECYCLE_STATE_RETIRED,
        ref.get().getVersionState().getVersionState());
    assertEquals(17L, ref.get().getVersionState().getVersionStateEpoch());
  }

  private void underLaunchPeer(String serviceName, Runnable operation) {
    underLaunchPeer(serviceName, "test", operation);
  }

  private void underLaunchPeer(String serviceName, String peerNamespace, Runnable operation) {
    ReflectionTestUtils.setField(service, "workloadNamespace", "test");
    GrpcPeerIdentity peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + peerNamespace + "/sa/" + serviceName)
            .orElseThrow();
    Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).run(operation);
  }

  private static PublishIntent selectedIntent(String requestId) {
    return new PublishIntent(
        CANONICAL_TENANT_ID,
        CANONICAL_VERSION_ID,
        requestId,
        "1",
        "notes",
        UUID.fromString("33333333-3333-4333-8333-333333333333"),
        UUID.fromString("44444444-4444-4444-8444-444444444444"),
        "sha256:" + "a".repeat(64));
  }

  private static PublishVersionRequest selectedPublishRequest(String requestId) {
    return PublishVersionRequest.newBuilder()
        .setTenantId(CANONICAL_TENANT_ID.toString())
        .setVersionId(CANONICAL_VERSION_ID.toString())
        .setExpectedVersionStateEpoch("1")
        .setSelectedCommitRequestId("33333333-3333-4333-8333-333333333333")
        .setSelectedCommitId("44444444-4444-4444-8444-444444444444")
        .setSelectedCommitDigest("sha256:" + "a".repeat(64))
        .setNotes("notes")
        .setPublishRequestId(requestId)
        .build();
  }

  private static <T> StreamObserver<T> observerFor(AtomicReference<T> ref) {
    return new GenericObserver<>(ref);
  }

  private AuthoredWorldLaunchDescriptorEvidence.Request launchRequest(
      String controlPlaneRequestId) {
    return new AuthoredWorldLaunchDescriptorEvidence.Request(
        "test",
        controlPlaneRequestId,
        CANONICAL_TENANT_ID,
        "silver-march",
        AUTHORED_SOURCE_OPERATION_ID,
        "sha256:" + "a".repeat(64),
        9L,
        false,
        null,
        false,
        null,
        false,
        null,
        false,
        null);
  }

  private AuthoredWorldLaunchDescriptorEvidence launchEvidence(
      AuthoredWorldLaunchDescriptorEvidence.Request request) {
    return AuthoredWorldLaunchDescriptorEvidence.create(
        request,
        "ld-1",
        7L,
        false,
        null,
        "{}",
        "genrev-1",
        11L,
        11L,
        "release-bundle:" + CANONICAL_TENANT_ID + ":7:11",
        false,
        null);
  }

  private net.firedevops.firemud.gamedesign.dto.ResolvedLaunchDescriptorDto launchDto(
      AuthoredWorldLaunchDescriptorEvidence evidence) {
    return new net.firedevops.firemud.gamedesign.dto.ResolvedLaunchDescriptorDto(
        evidence.launchDescriptorId(),
        evidence.canonicalTenantId().toString(),
        evidence.gameTemplateId(),
        evidence.controlPlaneRequestId(),
        evidence.versionId(),
        evidence.scriptPatchVersion(),
        evidence.runtimeFlagsJson(),
        evidence.generationConfigRevision(),
        evidence.versionStateEpoch(),
        evidence.releaseBundleId(),
        evidence.publishedReleaseBundleRef(),
        evidence.remapSetId(),
        evidence);
  }

  private ResolveLaunchDescriptorRequest resolveRequest(String controlPlaneRequestId) {
    return ResolveLaunchDescriptorRequest.newBuilder()
        .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
        .setGameTemplateId(9L)
        .setControlPlaneRequestId(controlPlaneRequestId)
        .setWorldSlug("silver-march")
        .setAuthoredWorldSourceOperationId(AUTHORED_SOURCE_OPERATION_ID.toString())
        .setExpectedAuthoredWorldSourceEvidenceDigest("sha256:" + "a".repeat(64))
        .build();
  }

  private TemplateRemapSetDto sampleRemapSetDto(
      TemplateRemapSetStatus status, String approvalReason, LocalDateTime approvedAt) {
    return new TemplateRemapSetDto(
        "remap-1",
        "tenant-1",
        7L,
        8L,
        status,
        "cutover prep",
        approvalReason,
        LocalDateTime.parse("2026-04-20T10:00:00"),
        approvedAt,
        List.of(
            new TemplateRemapEntryDto(
                "ENTITY", "CLASS_ASSIGNMENT", "class:warrior", "class:guardian")));
  }

  private static void assertCompleteBindingPermissionDenied(
      StreamObserver<net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse>
          observer) {
    var error = org.mockito.ArgumentCaptor.forClass(Throwable.class);
    Mockito.verify(observer).onError(error.capture());
    assertEquals(
        io.grpc.Status.Code.PERMISSION_DENIED,
        io.grpc.Status.fromThrowable(error.getValue()).getCode());
    Mockito.verifyNoMoreInteractions(observer);
  }

  private static final class GenericObserver<T> implements StreamObserver<T> {
    private final AtomicReference<T> ref;

    private GenericObserver(AtomicReference<T> ref) {
      this.ref = ref;
    }

    @Override
    public void onNext(T value) {
      ref.set(value);
    }

    @Override
    public void onError(Throwable t) {
      throw new AssertionError(t);
    }

    @Override
    public void onCompleted() {}
  }
}
