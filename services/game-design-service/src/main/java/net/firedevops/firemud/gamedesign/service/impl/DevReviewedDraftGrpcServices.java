package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.gamedesign.v1.DevCommittedDraftPublishRequest;
import net.firedevops.firemud.gamedesign.v1.DevCommittedDraftPublishResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartRequest;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Account-only receivers for the reviewed proposal and its credential-bound commit and publish. */
final class DevReviewedDraftGrpcServices {
  private static final Logger LOG = LoggerFactory.getLogger(DevReviewedDraftGrpcServices.class);
  private static final Status REFUSED =
      Status.FAILED_PRECONDITION.withDescription("Exact reviewed Draft phase unavailable");

  private DevReviewedDraftGrpcServices() {}

  static List<ServerServiceDefinition> bind(DevReviewedDraftService owner) {
    var account = new OrdinaryDevGdsReadRoleGuard("account-service");
    // Forward order: authenticate the workload peer before reading any credential metadata.
    return List.of(
        ServerInterceptors.interceptForward(new Proposal(owner), account),
        ServerInterceptors.interceptForward(new Phase(owner), account, new PhaseCredential()));
  }

  private static final class Proposal
      extends DevReviewedDraftProposalServiceGrpc.DevReviewedDraftProposalServiceImplBase {
    private final DevReviewedDraftService owner;

    private Proposal(DevReviewedDraftService owner) {
      this.owner = owner;
    }

    @Override
    public void stageWorldPart(
        StageWorldPartRequest wire, StreamObserver<StageWorldPartResponse> observer) {
      respond(observer, () -> owner.stage(wire));
    }

    @Override
    public void prepareReviewedDraft(
        DevReviewedDraftProposalRequest wire,
        StreamObserver<DevReviewedDraftProposalResponse> observer) {
      final DevReviewedDraftGrpcCodec.ProposalRequest request;
      try {
        request = DevReviewedDraftGrpcCodec.fromRequest(wire);
      } catch (IllegalArgumentException malformed) {
        observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      respond(
          observer, () -> DevReviewedDraftGrpcCodec.toResponse(request, owner.propose(request)));
    }
  }

  private static final class Phase
      extends DevReviewedDraftPhaseServiceGrpc.DevReviewedDraftPhaseServiceImplBase {
    private final DevReviewedDraftService owner;

    private Phase(DevReviewedDraftService owner) {
      this.owner = owner;
    }

    @Override
    public void commitReviewedDraft(
        DevReviewedDraftCommitRequest wire,
        StreamObserver<DevReviewedDraftCommitResponse> observer) {
      var credential = DevReviewedDraftPhaseCredentials.CONTEXT_KEY.get();
      final DevReviewedDraftGrpcCodec.CommitRequest request;
      try {
        request = DevReviewedDraftGrpcCodec.fromRequest(wire);
      } catch (IllegalArgumentException malformed) {
        observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      phase(
          observer,
          credential,
          DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod(),
          request.operationId(),
          request.digest(),
          creator -> {
            owner.commit(request, creator);
            return DevReviewedDraftGrpcCodec.toResponse(request);
          });
    }

    @Override
    public void publishCommittedDraft(
        DevCommittedDraftPublishRequest wire,
        StreamObserver<DevCommittedDraftPublishResponse> observer) {
      var credential = DevReviewedDraftPhaseCredentials.CONTEXT_KEY.get();
      final DevReviewedDraftGrpcCodec.PublishRequest request;
      try {
        request = DevReviewedDraftGrpcCodec.fromRequest(wire);
      } catch (IllegalArgumentException malformed) {
        observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      phase(
          observer,
          credential,
          DevReviewedDraftPhaseServiceGrpc.getPublishCommittedDraftMethod(),
          request.publishOperationId(),
          request.digest(),
          creator -> {
            owner.publish(request, creator);
            return DevReviewedDraftGrpcCodec.toResponse(request);
          });
    }
  }

  /** Releases the creator credential only to the exact method, operation and request it names. */
  private static <T> void phase(
      StreamObserver<T> observer,
      DevReviewedDraftPhaseCredentials.Credential credential,
      MethodDescriptor<?, ?> method,
      UUID operation,
      String digest,
      Function<String, T> phase) {
    final String creator;
    try {
      if (credential == null) throw new IllegalArgumentException("Phase credential required");
      creator = credential.creatorCredentialFor(method, operation, digest);
    } catch (IllegalArgumentException denied) {
      observer.onError(Status.UNAUTHENTICATED.asRuntimeException());
      return;
    }
    respond(observer, () -> phase.apply(creator));
  }

  private static final class PhaseCredential implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      final DevReviewedDraftPhaseCredentials.Credential credential;
      try {
        credential =
            DevReviewedDraftPhaseCredentials.readAuthenticated(headers, call.getMethodDescriptor());
      } catch (IllegalArgumentException denied) {
        call.close(Status.UNAUTHENTICATED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return Contexts.interceptCall(
          Context.current().withValue(DevReviewedDraftPhaseCredentials.CONTEXT_KEY, credential),
          call,
          headers,
          next);
    }
  }

  /** Descriptions are fixed: an owner or transport message could repeat request data. */
  private static <T> void respond(StreamObserver<T> observer, Supplier<T> phase) {
    final T response;
    try {
      response = phase.get();
    } catch (RuntimeException failure) {
      refuse(observer, failure);
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private static void refuse(StreamObserver<?> observer, RuntimeException cause) {
    // Types and origin only, for the same reason.
    LOG.warn(
        "Reviewed Draft phase refused: {} at {}",
        cause.getClass().getSimpleName(),
        cause.getStackTrace().length == 0 ? "unknown origin" : cause.getStackTrace()[0]);
    var status =
        switch (cause) {
          case StatusRuntimeException remote -> Status.fromCode(remote.getStatus().getCode());
          case IllegalArgumentException refused -> REFUSED;
          case IllegalStateException refused -> REFUSED;
          default -> Status.UNAVAILABLE;
        };
    observer.onError(status.asRuntimeException());
  }
}
