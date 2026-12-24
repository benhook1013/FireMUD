package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationBinding;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionBinding;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.TooManyRowsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.CannotCreateTransactionException;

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
  void boundDigestRejectsNonGameDesignPeerAndCallerContextBeforeOwnerReads() {
    for (var peer :
        List.of(
            "spiffe://firemud/ns/playable-dev/sa/account-service",
            "spiffe://firemud/ns/test/sa/game-design-service")) {
      var call = boundCall(GrpcPeerIdentity.parseUri(peer).orElseThrow());
      verify(call).close(eq(Status.PERMISSION_DENIED), any(Metadata.class));
      verify(call, never()).sendMessage(any());
    }
    var unauthenticated = boundCall(null);
    verify(unauthenticated).close(eq(Status.PERMISSION_DENIED), any(Metadata.class));
    verify(unauthenticated, never()).sendMessage(any());
    SessionContext.setContext(UUID.randomUUID().toString(), List.of(), Map.of());
    try {
      var caller = boundCall(gameDesign());
      verify(caller).close(eq(Status.PERMISSION_DENIED), any(Metadata.class));
      verify(caller, never()).sendMessage(any());
    } finally {
      SessionContext.clear();
    }
    verifyNoInteractions(identities, fence, authorization);
  }

  private static GrpcPeerIdentity gameDesign() {
    return GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/game-design-service")
        .orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private ServerCall<GetDraftDesignDigestRequest, GetDraftDesignDigestResponse> boundCall(
      GrpcPeerIdentity peer) {
    var method = WorldManagementServiceGrpc.getGetDraftDesignDigestMethod();
    var definition =
        (ServerMethodDefinition<GetDraftDesignDigestRequest, GetDraftDesignDigestResponse>)
            digest.bind().getMethod(method.getFullMethodName());
    var call =
        (ServerCall<GetDraftDesignDigestRequest, GetDraftDesignDigestResponse>)
            mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> {
          var listener = definition.getServerCallHandler().startCall(call, new Metadata());
          listener.onMessage(request());
          listener.onHalfClose();
        });
    return call;
  }

  @Test
  void boundDigestDistinguishesStorageFailuresFromUnresolvedEvidence() {
    var failures =
        Map.<RuntimeException, Status.Code>of(
            new DataAccessException("private storage detail"),
            Status.Code.UNAVAILABLE,
            new DataAccessException("private storage detail", new SQLException("test", "08006")),
            Status.Code.UNAVAILABLE,
            new DataAccessException("private storage detail", new SQLException("test", "40001")),
            Status.Code.ABORTED,
            new DataAccessException("private storage detail", new SQLException("test", "42000")),
            Status.Code.INTERNAL,
            new DataAccessException("private storage detail", new SQLException("test", "23503")),
            Status.Code.FAILED_PRECONDITION,
            new CannotCreateTransactionException("private storage detail"),
            Status.Code.UNAVAILABLE,
            new TooManyRowsException("private storage detail"),
            Status.Code.FAILED_PRECONDITION,
            new IllegalStateException("private unresolved detail"),
            Status.Code.FAILED_PRECONDITION);
    for (var failure : failures.entrySet()) {
      doThrow(failure.getKey())
          .when(identities)
          .readByCanonicalTarget("playable-dev", tenant, version, 7L);
      var call = boundCall(gameDesign());
      var status = ArgumentCaptor.forClass(Status.class);
      verify(call).close(status.capture(), any(Metadata.class));
      assertThat(status.getValue().getCode()).isEqualTo(failure.getValue());
      assertThat(String.valueOf(status.getValue().getDescription())).doesNotContain("private");
      verify(call, never()).sendMessage(any());
    }
    verifyNoInteractions(fence, authorization);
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

  private record RetainedOwner(
      WorldAuthoredSourceIntakeReceipt intake,
      AuthoredWorldSourceEvidence source,
      WorldDesignPublicationFenceEvidence.FrozenAttempt attempt,
      WorldDesignPublicationFenceEvidence freezeRequest,
      WorldDesignPublicationFenceEvidence.OwnerBinding expectedOwner,
      PublicationDigestRequestBinding expectedPublication) {}

  private RetainedOwner retainedOwner() {
    var identity = mock(WorldAuthoredVersionIdentityReceipt.class);
    var intake = mock(WorldAuthoredSourceIntakeReceipt.class);
    var source = mock(AuthoredWorldSourceEvidence.class);
    when(identity.sourceIntakeReceipt()).thenReturn(intake);
    when(identity.canonicalTenantId()).thenReturn(tenant);
    when(identity.canonicalVersionId()).thenReturn(version);
    when(identity.gameDesignVersionId()).thenReturn(7L);
    UUID identityOperation = UUID.randomUUID();
    UUID intakeRequest = UUID.randomUUID();
    UUID intakeOperation = UUID.randomUUID();
    UUID sourceOperation = UUID.randomUUID();
    String intakeRequestDigest = "sha256:" + "c".repeat(64);
    String sourceEvidenceDigest = "sha256:" + "d".repeat(64);
    String intakeReceiptDigest = "sha256:" + "e".repeat(64);
    when(identity.operationId()).thenReturn(identityOperation);
    when(intake.worldSlug()).thenReturn("world");
    when(intake.source()).thenReturn(source);
    when(source.provenanceKind()).thenReturn("NEW_GAME_ROW");
    when(intake.intakeRequestId()).thenReturn(intakeRequest);
    when(intake.operationId()).thenReturn(intakeOperation);
    when(intake.sourceOperationId()).thenReturn(sourceOperation);
    when(intake.requestDigest()).thenReturn(intakeRequestDigest);
    when(intake.sourceEvidenceDigest()).thenReturn(sourceEvidenceDigest);
    when(intake.receiptDigest()).thenReturn(intakeReceiptDigest);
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
    var expectedOwner =
        new WorldDesignPublicationFenceEvidence.OwnerBinding(
            "playable-dev",
            tenant,
            version,
            identityOperation,
            7L,
            intakeRequest,
            intakeOperation,
            intakeRequestDigest,
            sourceOperation,
            sourceEvidenceDigest,
            intakeReceiptDigest);
    var expectedPublication =
        PublicationDigestRequestBinding.full(tenant.toString(), "7", "publish-op");
    when(fence.readCurrentSelectedDigestAttempt(
            eq(expectedOwner), matchingPublication(expectedPublication)))
        .thenReturn(Optional.of(attempt));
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

    return new RetainedOwner(
        intake, source, attempt, freezeRequest, expectedOwner, expectedPublication);
  }

  private static PublicationDigestRequestBinding matchingPublication(
      PublicationDigestRequestBinding expected) {
    return argThat(actual ->
        actual != null
            && expected.canonicalPreimageHex().equals(actual.canonicalPreimageHex())
            && expected.requestDigest().equals(actual.requestDigest()));
  }

  @Test
  void exactRetainedOwnerDigestIsReturnedAndChangedFreezeRefused() {
    var retained = retainedOwner();
    var response = digest.readExact(request());
    assertThat(response.getTenantId()).isEqualTo(tenant.toString());
    assertThat(response.getVersionId()).isEqualTo("7");
    assertThat(response.getAppliedCommitId()).isEqualTo(commit.toString());
    assertThat(response.getContentDigest()).isEqualTo("b".repeat(64));
    assertThat(response.getDigestSchemaVersion()).isEqualTo(4);
    var call = boundCall(gameDesign());
    verify(call).sendMessage(response);
    verify(call).close(eq(Status.OK), any(Metadata.class));

    var changedAttempt = mock(WorldDesignPublicationFenceEvidence.FrozenAttempt.class);
    when(fence.readCurrentSelectedDigestAttempt(
            eq(retained.expectedOwner()), matchingPublication(retained.expectedPublication())))
        .thenReturn(Optional.of(retained.attempt()), Optional.of(changedAttempt));
    assertThatThrownBy(() -> digest.readExact(request()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Retained World checkpoint differs from original Account selection");
  }

  enum RetainedMismatch {
    WORLD_SLUG,
    SOURCE_PROVENANCE,
    VERSION_STATE_EPOCH,
    APPLIED_COMMIT,
    DIGEST_SCHEMA
  }

  @ParameterizedTest
  @EnumSource(RetainedMismatch.class)
  void mismatchedRetainedOwnerEvidenceIsRefused(RetainedMismatch mismatch) {
    var retained = retainedOwner();
    switch (mismatch) {
      case WORLD_SLUG -> when(retained.intake().worldSlug()).thenReturn("other");
      case SOURCE_PROVENANCE ->
          when(retained.source().provenanceKind()).thenReturn("RETAINED_GAME_V29");
      case VERSION_STATE_EPOCH -> when(retained.freezeRequest().versionStateEpoch()).thenReturn(2L);
      case APPLIED_COMMIT ->
          when(retained.attempt().checkpoint())
              .thenReturn(
                  new WorldDesignPublicationFenceEvidence.Checkpoint(
                      UUID.randomUUID().toString(), "b".repeat(64), 4));
      case DIGEST_SCHEMA ->
          when(retained.attempt().checkpoint())
              .thenReturn(
                  new WorldDesignPublicationFenceEvidence.Checkpoint(
                      commit.toString(), "b".repeat(64), 3));
    }

    boolean wrongSource =
        mismatch == RetainedMismatch.WORLD_SLUG || mismatch == RetainedMismatch.SOURCE_PROVENANCE;
    assertThatThrownBy(() -> digest.readExact(request()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            wrongSource
                ? "Exact fresh World source required"
                : "Retained World checkpoint differs from original Account selection");
    if (wrongSource) {
      verifyNoInteractions(fence, authorization);
    }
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
