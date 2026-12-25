package net.firedevops.firemud.accountservice.service.session;

import io.grpc.ManagedChannel;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Explicit Account-only GDS initial-Draft client. Owner supplies dedicated non-retrying mTLS
 * channel.
 */
final class AccountDevInitialDraftClient {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
  private final DevInitialDraftCreationServiceGrpc.DevInitialDraftCreationServiceBlockingStub stub;

  AccountDevInitialDraftClient(ManagedChannel channel) {
    stub =
        DevInitialDraftCreationServiceGrpc.newBlockingStub(Objects.requireNonNull(channel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER))
            .withMaxInboundMessageSize(DevInitialDraftCreationGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
            .withMaxOutboundMessageSize(DevInitialDraftCreationGrpcCodec.MAX_REQUEST_WIRE_BYTES);
  }

  DevInitialDraftCreationReceipt create(DevInitialDraftCreationRequest original) {
    outsideSql();
    UUID id = UUID.randomUUID();
    var response =
        stub.withDeadlineAfter(20, TimeUnit.SECONDS)
            .createInitialDraft(DevInitialDraftCreationGrpcCodec.request(id, original));
    return DevInitialDraftCreationGrpcCodec.verifyResponse(id, original, response);
  }

  DevInitialDraftCreationReceipt read(DevInitialDraftCreationRequest original) {
    outsideSql();
    UUID id = UUID.randomUUID();
    var response =
        stub.withDeadlineAfter(5, TimeUnit.SECONDS)
            .readInitialDraftReceipt(DevInitialDraftCreationGrpcCodec.request(id, original));
    return DevInitialDraftCreationGrpcCodec.verifyResponse(id, original, response);
  }

  /** Asks Game Design to settle a request whose grant expired. */
  DevInitialDraftOutcome resolveExpired(DevInitialDraftCreationRequest original) {
    outsideSql();
    UUID id = UUID.randomUUID();
    var response =
        stub.withDeadlineAfter(30, TimeUnit.SECONDS)
            .resolveExpiredInitialDraft(DevInitialDraftCreationGrpcCodec.request(id, original));
    return DevInitialDraftCreationGrpcCodec.verifyOutcome(id, original, response);
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Initial Draft RPC requires no ambient Account transaction");
    }
  }
}
