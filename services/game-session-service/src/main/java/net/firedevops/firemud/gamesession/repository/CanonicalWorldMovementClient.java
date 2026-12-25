package net.firedevops.firemud.gamesession.repository;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc.CanonicalPlayerMovementServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalMovementRouteRequest;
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

  /** Reads a route from World without accepting another actor or region as planning input. */
  Optional<CanonicalWorldMovementRoute> readRoute(
      CanonicalInitialPlayerLocationRequest placement, UUID expectedRegion, String direction) {
    return readRoute(placement, expectedRegion, direction, null);
  }

  Optional<CanonicalWorldMovementRoute> readRoute(
      CanonicalInitialPlayerLocationRequest placement,
      UUID expectedRegion,
      String direction,
      OperationDeadline deadline) {
    var request =
        ReadCanonicalMovementRouteRequest.newBuilder()
            .setSchemaVersion(1)
            .setPlacement(placement)
            .setDirection(direction)
            .build();
    final CanonicalWorldMovementRoute response;
    try {
      response =
          call(
              deadline,
              stub -> stub.withMaxOutboundMessageSize(16 * 1024).readMovementRoute(request));
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.NOT_FOUND) throw unavailable;
      return Optional.empty();
    }
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !placement.getPlacementOperationUuid().equals(response.getPlacementOperationUuid())
        || !placement.getCharacterUuid().equals(response.getCharacterUuid())
        || !direction.equals(response.getDirection())
        || !expectedRegion.toString().equals(response.getOperationalRegionUuid())
        || response.getLifecycleEpoch() != placement.getActiveLifecycleEpoch()
        || response.getFromRoomInstanceId() <= 0
        || response.getFromLocationVersion() < 0
        || response.getFromLocationVersion() == Long.MAX_VALUE
        || response.getToRoomInstanceId() <= 0
        || response.getFromRoomInstanceId() == response.getToRoomInstanceId()) {
      throw new IllegalStateException("World movement route changed the admitted room scope");
    }
    return Optional.of(response);
  }

  @Override
  public Optional<WorldReceipt> readReceipt(RetainedMove move) {
    return readReceipt(move, null);
  }

  Optional<WorldReceipt> readReceipt(RetainedMove move, OperationDeadline deadline) {
    try {
      return Optional.of(
          receipt(move, call(deadline, stub -> stub.readMovementReceipt(request(move)))));
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.NOT_FOUND) throw unavailable;
      return Optional.empty();
    }
  }

  @Override
  public WorldReceipt commit(RetainedMove move) {
    return commit(move, null);
  }

  WorldReceipt commit(RetainedMove move, OperationDeadline deadline) {
    return receipt(move, call(deadline, stub -> stub.commitMovement(request(move))));
  }

  /**
   * Ends a move whose outcome is unknown here. Empty is World's lasting answer that this effect did
   * not happen and can never be committed; any failure to answer is thrown.
   */
  Optional<WorldReceipt> settle(RetainedMove move, OperationDeadline deadline) {
    var response = call(deadline, stub -> stub.settleMovement(request(move)));
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !move.root().effectId().toString().equals(response.getEffectUuid())
        || !move.root().requestDigest().equals(response.getRequestDigest())) {
      throw new IllegalStateException("World movement returned a different result");
    }
    return switch (response.getOutcomeCase()) {
      case APPLIED -> Optional.of(receipt(move, response.getApplied()));
      case EXCLUDED -> {
        if (!response.getExcluded()) {
          throw new IllegalStateException("World movement returned no outcome");
        }
        yield Optional.empty();
      }
      case OUTCOME_NOT_SET -> throw new IllegalStateException("World movement returned no outcome");
    };
  }

  private <T> T call(
      OperationDeadline deadline, Function<CanonicalPlayerMovementServiceBlockingStub, T> rpc) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "World movement requires no ambient Game Session transaction");
    }
    return withPublishedInitializedStub(
        "World movement is unavailable",
        selected -> {
          var stub = selected.withMaxOutboundMessageSize(2048).withMaxInboundMessageSize(1024);
          if (deadline == null) return rpc.apply(stub.withDeadlineAfter(10, TimeUnit.SECONDS));
          if (deadline.isExpired())
            throw new IllegalStateException("Movement operation deadline expired");
          return rpc.apply(
              stub.withDeadline(
                  OperationDeadline.capGrpcDeadline(
                      deadline.toGrpcDeadline(), 10, TimeUnit.SECONDS)));
        });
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
