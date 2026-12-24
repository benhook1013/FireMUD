package net.firedevops.firemud.common.authoring;

import io.grpc.ManagedChannel;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.DevOperatorCustodyServiceGrpc;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;

/** Explicit GS-owned workload mTLS channel; account peer pinned, no caller bearer or retry. */
public final class GrpcPreseededAssignmentOperationClient {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/account-service";
  private final DevOperatorCustodyServiceGrpc.DevOperatorCustodyServiceBlockingStub stub;

  public GrpcPreseededAssignmentOperationClient(ManagedChannel channel) {
    stub =
        DevOperatorCustodyServiceGrpc.newBlockingStub(Objects.requireNonNull(channel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER))
            .withMaxInboundMessageSize(PreseededAssignmentOperationCodec.MAX_RESPONSE_BYTES)
            .withMaxOutboundMessageSize(PreseededAssignmentOperationCodec.MAX_REQUEST_BYTES);
  }

  public PreseededAssignmentOperationCodec.Result read(UUID operation) {
    return PreseededAssignmentOperationCodec.fromResponse(
        operation,
        stub.withDeadlineAfter(4, TimeUnit.SECONDS)
            .readPreseededOperation(PreseededAssignmentOperationCodec.request(operation)));
  }
}
