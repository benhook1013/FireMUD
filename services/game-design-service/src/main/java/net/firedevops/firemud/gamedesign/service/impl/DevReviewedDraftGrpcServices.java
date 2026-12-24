package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.function.Supplier;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;

/** Account-only receivers for the reviewed proposal and its credential-bound commit. */
final class DevReviewedDraftGrpcServices {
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
      final String creator;
      try {
        if (credential == null) throw new IllegalArgumentException("Phase credential required");
        creator =
            credential.creatorCredentialFor(
                DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod(),
                request.operationId(),
                request.digest());
      } catch (IllegalArgumentException denied) {
        observer.onError(Status.UNAUTHENTICATED.asRuntimeException());
        return;
      }
      respond(
          observer,
          () -> {
            owner.commit(request, creator);
            return DevReviewedDraftGrpcCodec.toResponse(request);
          });
    }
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
    } catch (StatusRuntimeException failure) {
      observer.onError(Status.fromCode(failure.getStatus().getCode()).asRuntimeException());
      return;
    } catch (org.springframework.dao.DataAccessException
        | org.jooq.exception.DataAccessException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    } catch (IllegalArgumentException | IllegalStateException refused) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact reviewed Draft phase unavailable")
              .asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
