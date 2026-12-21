package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.worldmanagement.client.CanonicalMovementDispatchClient;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Actor;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Location;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Move;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Receipt;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Scope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementReceipt;

/** The World owner of same-region location changes and immutable movement receipts. */
final class CanonicalPlayerMovementGrpcService
    extends CanonicalPlayerMovementServiceGrpc.CanonicalPlayerMovementServiceImplBase {
  private static final String GAME_SESSION = "game-session-service";
  private final String namespace;
  private final WorldPlayerMovementRepository movement;
  private final CanonicalMovementDispatchClient dispatch;

  CanonicalPlayerMovementGrpcService(
      String namespace,
      WorldPlayerMovementRepository movement,
      CanonicalMovementDispatchClient dispatch) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    this.namespace = namespace;
    this.movement = Objects.requireNonNull(movement, "movement");
    this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
  }

  @Override
  public void readMovementReceipt(
      CanonicalMovementDispatch request, StreamObserver<CanonicalWorldMovementReceipt> observer) {
    execute(request, observer, false);
  }

  @Override
  public void commitMovement(
      CanonicalMovementDispatch request, StreamObserver<CanonicalWorldMovementReceipt> observer) {
    execute(request, observer, true);
  }

  private void execute(
      CanonicalMovementDispatch request,
      StreamObserver<CanonicalWorldMovementReceipt> observer,
      boolean commit) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !GAME_SESSION.equals(peer.service())
        || !namespace.equals(peer.namespace())
        || !("spiffe://firemud/ns/" + namespace + "/sa/" + GAME_SESSION).equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }

    final Move move;
    try {
      move = parse(request);
    } catch (IllegalArgumentException malformed) {
      observer.onError(
          Status.INVALID_ARGUMENT.withDescription("Expected an exact move").asRuntimeException());
      return;
    }

    final Receipt receipt;
    try {
      if (commit) {
        dispatch.requirePendingDispatch(request);
        receipt = movement.commit(move);
      } else {
        receipt = movement.readReceipt(move).orElse(null);
      }
    } catch (StatusRuntimeException unavailable) {
      var status =
          unavailable.getStatus().getCode() == Status.Code.FAILED_PRECONDITION
              ? Status.FAILED_PRECONDITION
              : Status.UNAVAILABLE;
      observer.onError(
          status
              .withDescription("Game Session movement authority unavailable")
              .asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE.withDescription("World movement unavailable").asRuntimeException());
      return;
    }
    if (receipt == null) {
      observer.onError(Status.NOT_FOUND.asRuntimeException());
      return;
    }
    observer.onNext(
        CanonicalWorldMovementReceipt.newBuilder()
            .setSchemaVersion(1)
            .setEffectUuid(receipt.effectId().toString())
            .setRequestDigest(receipt.requestDigest())
            .setToRoomInstanceId(receipt.destination().roomInstanceId())
            .setToLocationVersion(receipt.destination().version())
            .build());
    observer.onCompleted();
  }

  private static Move parse(CanonicalMovementDispatch request) {
    if (request.getSchemaVersion() != 1
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getSerializedSize() > 2048
        || !request.getCommandId().matches("[A-Za-z0-9_-]{1,64}")
        || !request.getRequestDigest().matches("sha256:[0-9a-f]{64}")
        || request.getRegionEpoch() <= 0
        || request.getExecutorFence() <= 0
        || request.getToRoomInstanceId() <= 0
        || request.getToRoomInstanceId() == request.getFromRoomInstanceId()
        || request.getFromLocationVersion() == Long.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid movement dispatch request");
    }
    var actor =
        new Actor(
            new Scope(
                uuid(request.getCanonicalTenantUuid()),
                uuid(request.getCanonicalGameInstanceUuid()),
                uuid(request.getPlayableStateNamespaceUuid()),
                request.getPlayableStateScope()),
            uuid(request.getCharacterUuid()));
    var effect = uuid(request.getEffectUuid());
    if (effect.version() != 7 || effect.variant() != 2) {
      throw new IllegalArgumentException("Expected a UUIDv7 movement effect");
    }
    return new Move(
        actor,
        effect,
        request.getRequestDigest(),
        uuid(request.getOperationalRegionUuid()),
        request.getRegionEpoch(),
        request.getExecutorFence(),
        new Location(request.getFromRoomInstanceId(), request.getFromLocationVersion()),
        request.getToRoomInstanceId());
  }

  private static UUID uuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value) || uuid.equals(new UUID(0, 0))) {
      throw new IllegalArgumentException("Expected a non-nil canonical UUID");
    }
    return uuid;
  }
}
