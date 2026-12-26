package net.firedevops.firemud.gamesession.service.impl;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptRequest;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.gamesession.v1.ResolveExpiredFirstWalkLaunchRequest;

/**
 * Account's readback of one finished launch, and the permanent refusal of one that expired unused.
 * An unfinished or unknown launch has no answer.
 */
final class FirstWalkLaunchReceiptReadGrpcService
    extends FirstWalkLaunchReceiptReadServiceGrpc.FirstWalkLaunchReceiptReadServiceImplBase {
  private static final String ACCOUNT = "spiffe://firemud/ns/playable-dev/sa/account-service";
  private final OrdinaryFirstWalkLaunchRepository launches;

  FirstWalkLaunchReceiptReadGrpcService(OrdinaryFirstWalkLaunchRepository launches) {
    this.launches = Objects.requireNonNull(launches, "launches");
  }

  @Override
  public void readFirstWalkLaunchReceipt(
      ReadFirstWalkLaunchReceiptRequest wire,
      StreamObserver<ReadFirstWalkLaunchReceiptResponse> observer) {
    if (!admit(observer)) return;
    final UUID operation;
    try {
      operation = UUID.fromString(wire.getOperatorOperationId());
      DraftAuthorizationFenceBinding.requireUuid(operation);
      if (wire.getSchemaVersion() != 1
          || !wire.getUnknownFields().asMap().isEmpty()
          || !operation.toString().equals(wire.getOperatorOperationId())
          || !wire.getRequestDigest().matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalArgumentException("Exact launch receipt selector required");
      }
    } catch (IllegalArgumentException malformed) {
      malformed(observer);
      return;
    }
    answer(operation, wire.getRequestDigest(), () -> {}, observer);
  }

  @Override
  public void resolveExpiredFirstWalkLaunch(
      ResolveExpiredFirstWalkLaunchRequest wire,
      StreamObserver<ReadFirstWalkLaunchReceiptResponse> observer) {
    if (!admit(observer)) return;
    final OrdinaryFirstWalkLaunchRefusal refusal;
    try {
      refusal = OrdinaryFirstWalkLaunchRefusal.decode(wire.getCanonicalRefusal().toByteArray());
      if (wire.getSchemaVersion() != 1 || !wire.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("Exact expired launch selector required");
      }
    } catch (IllegalArgumentException malformed) {
      malformed(observer);
      return;
    }
    answer(
        refusal.operatorOperationId(),
        refusal.requestDigest(),
        () -> launches.refuseExpired(refusal, wire.getActivationExcluded()),
        observer);
  }

  private static boolean admit(StreamObserver<?> observer) {
    var peer = GrpcPeerIdentity.current();
    if (peer != null
        && ACCOUNT.equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext()) return true;
    observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
    return false;
  }

  private static void malformed(StreamObserver<?> observer) {
    observer.onError(
        Status.INVALID_ARGUMENT
            .withDescription("Exact launch receipt selector required")
            .asRuntimeException());
  }

  /** Runs the decision, then answers only from the receipt or refusal that is retained. */
  private void answer(
      UUID operation,
      String requestDigest,
      Runnable decision,
      StreamObserver<ReadFirstWalkLaunchReceiptResponse> observer) {
    var response =
        ReadFirstWalkLaunchReceiptResponse.newBuilder()
            .setSchemaVersion(1)
            .setOperatorOperationId(operation.toString());
    try {
      decision.run();
      var launch = launches.read(operation).orElse(null);
      byte[] receipt = launch == null ? null : launch.receipt();
      var refusal = launches.readRefusal(operation).orElse(null);
      if (receipt != null && launch.request().digest().equals(requestDigest)) {
        response.setCanonicalLaunchReceipt(
            ByteString.copyFrom(OrdinaryFirstWalkLaunchResult.decode(receipt).canonicalBytes()));
      } else if (refusal != null && refusal.requestDigest().equals(requestDigest)) {
        response.setCanonicalRefusal(ByteString.copyFrom(refusal.canonicalBytes()));
      } else {
        observer.onError(
            Status.FAILED_PRECONDITION
                .withDescription("Exact launch has no terminal result")
                .asRuntimeException());
        return;
      }
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Exact launch result unavailable")
              .asRuntimeException());
      return;
    }
    observer.onNext(response.build());
    observer.onCompleted();
  }
}
