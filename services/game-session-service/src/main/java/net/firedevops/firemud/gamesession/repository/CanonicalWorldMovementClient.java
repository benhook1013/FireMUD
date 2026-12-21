package net.firedevops.firemud.gamesession.repository;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc.CanonicalPlayerMovementServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementReceipt;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Executes and recovers movement against the authenticated World owner. */
final class CanonicalWorldMovementClient
    extends AbstractReloadingBlockingGrpcClient<CanonicalPlayerMovementServiceBlockingStub>
    implements CanonicalMovementExecutor.World {
  private final String expectedPeer;

  CanonicalWorldMovementClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        endpoints,
        FileBackedGrpcMtlsPolicy.require(
            tlsProperties,
            "Canonical World movement",
            "Canonical World movement requires file-backed workload mTLS",
            "Canonical World movement requires workload mTLS"),
        channels,
        CanonicalWorldMovementClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/world-management-service";
  }

  void init() throws SSLException, IOException {
    initOnce("World movement client was closed", "World movement client has no stub");
  }

  @Override
  public Optional<WorldReceipt> readReceipt(RetainedMove move) {
    var stub = call();
    try {
      return Optional.of(receipt(move, stub.readMovementReceipt(request(move))));
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.NOT_FOUND) throw unavailable;
      return Optional.empty();
    }
  }

  @Override
  public WorldReceipt commit(RetainedMove move) {
    return receipt(move, call().commitMovement(request(move)));
  }

  private CanonicalPlayerMovementServiceBlockingStub call() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "World movement requires no ambient Game Session transaction");
    }
    return requireInitializedStub("World movement is unavailable")
        .withDeadlineAfter(10, TimeUnit.SECONDS)
        .withMaxOutboundMessageSize(2048)
        .withMaxInboundMessageSize(1024);
  }

  private static CanonicalMovementDispatch request(RetainedMove move) {
    var plan = move.plan();
    return CanonicalMovementDispatch.newBuilder()
        .setSchemaVersion(1)
        .setCanonicalTenantUuid(plan.tenantId().toString())
        .setCanonicalGameInstanceUuid(plan.gameInstanceId().toString())
        .setPlayableStateNamespaceUuid(plan.namespaceId().toString())
        .setPlayableStateScope(plan.playableStateScope())
        .setCharacterUuid(plan.characterId().toString())
        .setOperationalRegionUuid(plan.regionId().toString())
        .setRegionEpoch(plan.regionEpoch())
        .setExecutorFence(plan.executorFence())
        .setCommandId(plan.commandId())
        .setFromRoomInstanceId(plan.fromRoomId())
        .setFromLocationVersion(plan.fromLocationVersion())
        .setToRoomInstanceId(plan.toRoomId())
        .setEffectUuid(move.root().effectId().toString())
        .setRequestDigest(move.root().requestDigest())
        .build();
  }

  private static WorldReceipt receipt(RetainedMove move, CanonicalWorldMovementReceipt response) {
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !move.root().effectId().toString().equals(response.getEffectUuid())
        || !move.root().requestDigest().equals(response.getRequestDigest())
        || move.plan().toRoomId() != response.getToRoomInstanceId()
        || move.plan().fromLocationVersion() + 1 != response.getToLocationVersion()) {
      throw new IllegalStateException("World movement returned a different result");
    }
    return new WorldReceipt(
        move.root().effectId(),
        response.getRequestDigest(),
        response.getToRoomInstanceId(),
        response.getToLocationVersion());
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  @Override
  protected String defaultTarget() {
    return "world-management-service:6565";
  }

  @Override
  protected CanonicalPlayerMovementServiceBlockingStub buildStub(ManagedChannel channel) {
    return CanonicalPlayerMovementServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeer));
  }
}
