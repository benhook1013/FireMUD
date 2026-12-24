package net.firedevops.firemud.gamesession.service.impl;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptRequest;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;

/** Account's readback of one finished launch. An unfinished or unknown launch has no answer. */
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
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !ACCOUNT.equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final UUID operation;
    try {
      operation = UUID.fromString(wire.getOperatorOperationId());
      if (wire.getSchemaVersion() != 1
          || !wire.getUnknownFields().asMap().isEmpty()
          || !operation.toString().equals(wire.getOperatorOperationId())
          || !wire.getRequestDigest().matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalArgumentException("Exact launch receipt selector required");
      }
    } catch (IllegalArgumentException malformed) {
      observer.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Exact launch receipt selector required")
              .asRuntimeException());
      return;
    }
    final ReadFirstWalkLaunchReceiptResponse response;
    try {
      var launch = launches.read(operation).orElse(null);
      byte[] receipt = launch == null ? null : launch.receipt();
      if (receipt == null || !launch.request().digest().equals(wire.getRequestDigest())) {
        observer.onError(
            Status.FAILED_PRECONDITION
                .withDescription("Exact launch has no terminal receipt")
                .asRuntimeException());
        return;
      }
      response =
          ReadFirstWalkLaunchReceiptResponse.newBuilder()
              .setSchemaVersion(1)
              .setOperatorOperationId(operation.toString())
              .setCanonicalLaunchReceipt(
                  ByteString.copyFrom(
                      OrdinaryFirstWalkLaunchResult.decode(receipt).canonicalBytes()))
              .build();
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Exact launch receipt unavailable")
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
