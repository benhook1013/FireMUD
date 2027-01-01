package net.firedevops.firemud.accountservice.service.session;

import io.grpc.CallCredentials;
import io.grpc.Channel;
import io.grpc.CompositeCallCredentials;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldHelpTopics;
import net.firedevops.firemud.common.authoring.WorldManifest;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Account's private calls to Game Design's reviewed Draft listener, over a non-retrying channel.
 */
final class AccountDevReviewedDraftClient {
  private static final String GDS = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
  // Covers Game Design's own bounded owner calls, of which World's save may take 30 seconds and the
  // others five each, and its short transactions.
  private static final long COMMIT_DEADLINE_SECONDS = 70;
  private static final long PROPOSAL_DEADLINE_SECONDS = 20;
  // A publication calls every owner in turn, each with its own bounded deadline.
  private static final long PUBLISH_DEADLINE_SECONDS = 180;
  private final DevReviewedDraftProposalServiceGrpc.DevReviewedDraftProposalServiceBlockingStub
      proposals;
  private final DevReviewedDraftPhaseServiceGrpc.DevReviewedDraftPhaseServiceBlockingStub phases;

  AccountDevReviewedDraftClient(Channel channel) {
    Objects.requireNonNull(channel);
    var peer = new GrpcServerPeerIdentityClientInterceptor(GDS);
    proposals =
        DevReviewedDraftProposalServiceGrpc.newBlockingStub(channel)
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(GDS))
            .withInterceptors(peer)
            .withMaxInboundMessageSize(DevReviewedDraftGrpcCodec.MAX_PROPOSAL_RESPONSE_WIRE_BYTES);
    phases =
        DevReviewedDraftPhaseServiceGrpc.newBlockingStub(channel)
            .withInterceptors(peer)
            .withMaxInboundMessageSize(DevReviewedDraftGrpcCodec.MAX_COMMIT_RESPONSE_WIRE_BYTES);
  }

  DraftCommitBinding propose(ProposalRequest request) {
    outsideSql();
    var wire = DevReviewedDraftGrpcCodec.toRequest(request);
    try {
      return DevReviewedDraftGrpcCodec.fromResponse(
          request,
          proposals
              .withDeadlineAfter(PROPOSAL_DEADLINE_SECONDS, TimeUnit.SECONDS)
              .prepareReviewedDraft(wire));
    } catch (StatusRuntimeException failure) {
      throw sanitized(failure);
    }
  }

  /** Stream from the creator's file. The Account reservation never stores the content itself. */
  void stage(DraftCommitBinding binding, WorldContent content) {
    outsideSql();
    if (!binding.world().orElseThrow().equals(content.manifest()))
      throw new IllegalStateException("Content differs from the reserved Draft");
    var topics = WorldHelpTopics.of(content);
    sendPart(binding, topics.digest(), topics.canonicalBytes());
    sendPart(binding, content.things().digest(), content.things().canonicalBytes());
    WorldManifest.split(content, (part, bytes) -> sendPart(binding, part.digest(), bytes));
  }

  private void sendPart(DraftCommitBinding binding, String digest, byte[] bytes) {
    try {
      var reply =
          proposals
              .withDeadlineAfter(PROPOSAL_DEADLINE_SECONDS, TimeUnit.SECONDS)
              .stageWorldPart(DevReviewedDraftGrpcCodec.stage(binding, digest, bytes));
      if (!reply.equals(DevReviewedDraftGrpcCodec.proposalReceipt(binding.commitId(), digest)))
        throw new IllegalStateException("World part receipt differs");
    } catch (StatusRuntimeException failure) {
      throw sanitized(failure);
    }
  }

  /** A failure is always an unknown outcome; the caller settles from durable owner readbacks. */
  void commit(CommitRequest request, String creatorCredential) {
    outsideSql();
    var wire = DevReviewedDraftGrpcCodec.toRequest(request);
    var credentials =
        credentials(
            DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod(),
            request.operationId(),
            request.digest(),
            creatorCredential);
    try {
      DevReviewedDraftGrpcCodec.verifyResponse(
          request,
          phases
              .withCallCredentials(credentials)
              .withDeadlineAfter(COMMIT_DEADLINE_SECONDS, TimeUnit.SECONDS)
              .commitReviewedDraft(wire));
    } catch (StatusRuntimeException failure) {
      throw sanitized(failure);
    }
  }

  /** As with commit, the reply only acknowledges; Account's own settlement decides the outcome. */
  void publish(PublishRequest request, String creatorCredential) {
    outsideSql();
    var wire = DevReviewedDraftGrpcCodec.toRequest(request);
    var credentials =
        credentials(
            DevReviewedDraftPhaseServiceGrpc.getPublishCommittedDraftMethod(),
            request.publishOperationId(),
            request.digest(),
            creatorCredential);
    try {
      DevReviewedDraftGrpcCodec.verifyResponse(
          request,
          phases
              .withCallCredentials(credentials)
              .withDeadlineAfter(PUBLISH_DEADLINE_SECONDS, TimeUnit.SECONDS)
              .publishCommittedDraft(wire));
    } catch (StatusRuntimeException failure) {
      throw sanitized(failure);
    }
  }

  private static CallCredentials credentials(
      MethodDescriptor<?, ?> method, UUID operation, String digest, String creatorCredential) {
    return new CompositeCallCredentials(
        new GrpcServerPeerIdentityCallCredentials(GDS),
        DevReviewedDraftPhaseCredentials.forCall(method, operation, digest, creatorCredential));
  }

  private static StatusRuntimeException sanitized(StatusRuntimeException failure) {
    return Status.fromCode(failure.getStatus().getCode())
        .withDescription("Exact reviewed Draft phase unavailable")
        .asRuntimeException();
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Reviewed Draft RPC requires no ambient transaction");
    }
  }
}
