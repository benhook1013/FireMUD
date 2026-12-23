package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationBinding;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionBinding;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.junit.jupiter.api.Test;

class WorldPlayableDevSelectedDigestTest {
  private static final String SHA = "sha256:" + "a".repeat(64);
  private final UUID tenant = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final UUID commit = UUID.randomUUID();
  private final WorldAuthoredVersionIdentityRepository identities =
      mock(WorldAuthoredVersionIdentityRepository.class);
  private final WorldDesignPublicationFenceRepository fence =
      mock(WorldDesignPublicationFenceRepository.class);
  private final WorldSelectedDraftPublicationAuthorizationRepository authorization =
      mock(WorldSelectedDraftPublicationAuthorizationRepository.class);
  private final WorldPlayableDevSelectedDigest digest =
      new WorldPlayableDevSelectedDigest(
          new WorldPlayableDevAuthoringManualFactory.Target(tenant, version, 7L),
          "world",
          identities,
          fence,
          authorization);

  @Test
  void onlyTheSelectedDigestGeneratedDescriptorIsMounted() {
    var service = digest.bind();
    var method = WorldManagementServiceGrpc.getGetDraftDesignDigestMethod();
    assertThat(service.getMethods()).hasSize(1);
    assertThat(service.getMethod(method.getFullMethodName()).getMethodDescriptor())
        .isSameAs(method);
  }

  @Test
  void wrongCanonicalScopeOrPublicationDigestRefusedBeforeOwnerReads() {
    var request = request();
    assertThatThrownBy(() -> digest.readExact(request.toBuilder().setTenantId("9").build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> digest.readExact(request.toBuilder().setRequestDigest("a".repeat(64)).build()))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(identities, fence, authorization);
  }

  @Test
  void exactRetainedOwnerDigestIsReturnedAndChangedFreezeRefused() {
    var identity = mock(WorldAuthoredVersionIdentityReceipt.class);
    var intake = mock(WorldAuthoredSourceIntakeReceipt.class);
    var source = mock(AuthoredWorldSourceEvidence.class);
    when(identity.sourceIntakeReceipt()).thenReturn(intake);
    when(identity.canonicalTenantId()).thenReturn(tenant);
    when(identity.canonicalVersionId()).thenReturn(version);
    when(identity.gameDesignVersionId()).thenReturn(7L);
    when(identity.operationId()).thenReturn(UUID.randomUUID());
    when(intake.worldSlug()).thenReturn("world");
    when(intake.source()).thenReturn(source);
    when(source.provenanceKind()).thenReturn("NEW_GAME_ROW");
    when(intake.intakeRequestId()).thenReturn(UUID.randomUUID());
    when(intake.operationId()).thenReturn(UUID.randomUUID());
    when(intake.sourceOperationId()).thenReturn(UUID.randomUUID());
    when(intake.requestDigest()).thenReturn(SHA);
    when(intake.sourceEvidenceDigest()).thenReturn(SHA);
    when(intake.receiptDigest()).thenReturn(SHA);
    when(identities.readByCanonicalTarget("playable-dev", tenant, version, 7L))
        .thenReturn(Optional.of(identity));
    var attempt = mock(WorldDesignPublicationFenceEvidence.FrozenAttempt.class);
    var freezeRequest = mock(WorldDesignPublicationFenceEvidence.class);
    when(attempt.request()).thenReturn(freezeRequest);
    when(freezeRequest.versionStateEpoch()).thenReturn(1L);
    when(attempt.checkpoint())
        .thenReturn(
            new WorldDesignPublicationFenceEvidence.Checkpoint(
                commit.toString(), "b".repeat(64), 4));
    when(fence.readCurrentSelectedDigestAttempt(any(), any())).thenReturn(Optional.of(attempt));
    var account = mock(AccountPublicationAuthorizationBinding.class);
    var input = mock(AccountPublicationAuthorizationBinding.PreallocationInput.class);
    var selected = mock(AuthoredDraftPublishSelectionBinding.class);
    var target = mock(DraftCommitBinding.TargetProof.class);
    var selectedCommit = mock(DraftCommitBinding.class);
    when(account.input()).thenReturn(input);
    when(input.selection()).thenReturn(selected);
    when(selected.target()).thenReturn(target);
    when(target.canonicalTenantId()).thenReturn(tenant);
    when(target.canonicalVersionId()).thenReturn(version);
    when(target.gameDesignVersionRowId()).thenReturn(7L);
    when(target.sourceProvenanceKind()).thenReturn("NEW_GAME_ROW");
    when(selected.selectedCommit()).thenReturn(selectedCommit);
    when(selectedCommit.commitId()).thenReturn(commit);
    when(selected.intent())
        .thenReturn(
            new AuthoredDraftPublishSelectionBinding.PublishIntent(
                tenant, version, "publish-op", "1", "notes", UUID.randomUUID(), commit, SHA));
    when(authorization.readCommitted(eq(attempt))).thenReturn(Optional.of(account));

    var response = digest.readExact(request());
    assertThat(response.getTenantId()).isEqualTo(tenant.toString());
    assertThat(response.getVersionId()).isEqualTo("7");
    assertThat(response.getAppliedCommitId()).isEqualTo(commit.toString());
    assertThat(response.getContentDigest()).isEqualTo("b".repeat(64));
    assertThat(response.getDigestSchemaVersion()).isEqualTo(4);

    when(fence.readCurrentSelectedDigestAttempt(any(), any()))
        .thenReturn(Optional.of(attempt), Optional.empty());
    assertThatThrownBy(() -> digest.readExact(request())).isInstanceOf(RuntimeException.class);
  }

  private GetDraftDesignDigestRequest request() {
    var binding = PublicationDigestRequestBinding.full(tenant.toString(), "7", "publish-op");
    return GetDraftDesignDigestRequest.newBuilder()
        .setTenantId(binding.tenantId())
        .setVersionId(binding.versionId())
        .setPublishRequestId(binding.publishRequestId())
        .setDerivedWorkflowIdentity(binding.derivedWorkflowIdentity())
        .setRequestDigest(binding.requestDigest())
        .build();
  }
}
