package net.firedevops.firemud.common.authoring;

import io.grpc.ManagedChannel;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.DevOperatorCustodyServiceGrpc;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit private mTLS client; owner supplies and closes a dedicated non-retrying channel. */
public final class GrpcDevOperatorCustodyClient {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/account-service";
  private final DevOperatorCustodyServiceGrpc.DevOperatorCustodyServiceBlockingStub stub;

  public GrpcDevOperatorCustodyClient(ManagedChannel channel) {
    stub =
        DevOperatorCustodyServiceGrpc.newBlockingStub(Objects.requireNonNull(channel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER))
            .withMaxInboundMessageSize(DevOperatorCustodyGrpcCodec.MAX_WIRE_BYTES)
            .withMaxOutboundMessageSize(DevOperatorCustodyGrpcCodec.MAX_WIRE_BYTES);
  }

  public DevOperatorCustody readCustody(DevOperatorAction.Kind kind, UUID target, String digest) {
    outsideSql();
    var req = DevOperatorCustodyGrpcCodec.request(UUID.randomUUID(), target, digest, null);
    var call = stub.withDeadlineAfter(5, TimeUnit.SECONDS);
    return DevOperatorCustodyGrpcCodec.verifyResponse(
        req,
        kind,
        switch (kind) {
          case CREATE_DRAFT -> call.readDraft(req);
          case ASSIGN_PRESEEDED -> call.readPreseeded(req);
          case LAUNCH_FIRST_WALK -> throw launchHasItsOwnClient();
        });
  }

  public DevOperatorGrant requireCurrent(DevOperatorAction action) {
    outsideSql();
    var req =
        DevOperatorCustodyGrpcCodec.request(
            UUID.randomUUID(), action.targetOperationId(), action.requestDigest(), action);
    var call = stub.withDeadlineAfter(5, TimeUnit.SECONDS);
    var result =
        DevOperatorCustodyGrpcCodec.verifyResponse(
            req,
            action.kind(),
            switch (action.kind()) {
              case CREATE_DRAFT -> call.currentDraft(req);
              case ASSIGN_PRESEEDED -> call.currentPreseeded(req);
              case LAUNCH_FIRST_WALK -> throw launchHasItsOwnClient();
            });
    if (result.outcome() != DevOperatorCustody.Outcome.HELD
        || System.currentTimeMillis() >= result.grant().validBeforeEpochMillis()) {
      throw new IllegalStateException("Current developer operator hold unavailable");
    }
    return result.grant();
  }

  public DevOperatorCustody settle(DevOperatorAction action) {
    outsideSql();
    var req =
        DevOperatorCustodyGrpcCodec.request(
            UUID.randomUUID(), action.targetOperationId(), action.requestDigest(), action);
    var call = stub.withDeadlineAfter(10, TimeUnit.SECONDS);
    var result =
        DevOperatorCustodyGrpcCodec.verifyResponse(
            req,
            action.kind(),
            switch (action.kind()) {
              case CREATE_DRAFT -> call.settleDraft(req);
              case ASSIGN_PRESEEDED -> call.settlePreseeded(req);
              case LAUNCH_FIRST_WALK -> throw launchHasItsOwnClient();
            });
    if (result.outcome() == DevOperatorCustody.Outcome.HELD) {
      throw new IllegalStateException("Developer operator terminal unavailable");
    }
    return result;
  }

  /** Launch custody is addressed by operator operation through its own Account service. */
  private static IllegalArgumentException launchHasItsOwnClient() {
    return new IllegalArgumentException("Launch custody does not use this client");
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Developer operator RPC requires no ambient transaction");
    }
  }
}
