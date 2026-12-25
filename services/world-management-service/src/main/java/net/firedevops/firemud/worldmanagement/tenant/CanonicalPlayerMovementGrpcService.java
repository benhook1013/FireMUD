package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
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
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementSettlement;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalMovementRouteRequest;

/** The World owner of same-region location changes and immutable movement receipts. */
final class CanonicalPlayerMovementGrpcService
    extends CanonicalPlayerMovementServiceGrpc.CanonicalPlayerMovementServiceImplBase {
  private static final String GAME_SESSION = "game-session-service";
  private final String namespace;
  private final WorldPlayerMovementRepository movement;
  private final CanonicalInitialPlayerLocationService locations;
  private final CanonicalMovementDispatchClient dispatch;

  CanonicalPlayerMovementGrpcService(
      String namespace,
      WorldPlayerMovementRepository movement,
      CanonicalInitialPlayerLocationService locations,
      CanonicalMovementDispatchClient dispatch) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    this.namespace = namespace;
    this.movement = Objects.requireNonNull(movement, "movement");
    this.locations = Objects.requireNonNull(locations, "locations");
    this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
  }

  @Override
  public void readMovementRoute(
      ReadCanonicalMovementRouteRequest request,
      StreamObserver<CanonicalWorldMovementRoute> observer) {
    if (!hasGameSessionPeer()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }

    final CanonicalInitialPlayerLocationGrpcCodec.Selection selection;
    try {
      if (request.getSchemaVersion() != 1
          || !request.hasPlacement()
          || !request.getUnknownFields().asMap().isEmpty()
          || request.getSerializedSize() > 16 * 1024
          || request.getDirection().isBlank()
          || request.getDirection().length() > 32) {
        throw new IllegalArgumentException("Invalid movement route request");
      }
      selection = CanonicalInitialPlayerLocationGrpcCodec.fromRegionRequest(request.getPlacement());
    } catch (IllegalArgumentException malformed) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }

    final WorldPlayerMovementRepository.MovementRoute route;
    try {
      route = locations.readMovementRoute(selection, request.getDirection()).orElse(null);
    } catch (StatusRuntimeException rejected) {
      var code = rejected.getStatus().getCode();
      observer.onError(
          (code == Status.Code.FAILED_PRECONDITION || code == Status.Code.NOT_FOUND
                  ? Status.FAILED_PRECONDITION
                  : Status.UNAVAILABLE)
              .withDescription("World movement route unavailable")
              .asRuntimeException());
      return;
    } catch (WorldCanonicalInitialPlayerLocationRepository.OperationBindingConflictException
        | WorldCanonicalInitialPlayerLocationRepository.InvalidInitialLocationEvidenceException
        | WorldCanonicalInitialPlayerLocationRepository.InvalidInitialLocationReadbackException
        | WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException rejected) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact placement evidence is unavailable")
              .asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("World movement route unavailable")
              .asRuntimeException());
      return;
    }
    if (route == null) {
      observer.onError(Status.NOT_FOUND.asRuntimeException());
      return;
    }

    var source = route.source();
    observer.onNext(
        CanonicalWorldMovementRoute.newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(selection.placementOperationId().toString())
            .setCharacterUuid(selection.characterId().toString())
            .setDirection(request.getDirection())
            .setFromRoomInstanceId(source.location().roomInstanceId())
            .setFromLocationVersion(source.location().version())
            .setToRoomInstanceId(route.destinationRoomId())
            .setOperationalRegionUuid(source.operationalRegionId().toString())
            .setLifecycleEpoch(source.lifecycleEpoch())
            .build());
    observer.onCompleted();
  }

  @Override
  public void readMovementReceipt(
      CanonicalMovementDispatch request, StreamObserver<CanonicalWorldMovementReceipt> observer) {
    execute(
        request,
        observer,
        move -> movement.readReceipt(move).map(CanonicalPlayerMovementGrpcService::receipt));
  }

  @Override
  public void commitMovement(
      CanonicalMovementDispatch request, StreamObserver<CanonicalWorldMovementReceipt> observer) {
    execute(
        request,
        observer,
        move -> {
          dispatch.requirePendingDispatch(request);
          return Optional.of(receipt(movement.commit(move)));
        });
  }

  /** Asks nothing of Game Session: its process that prepared this move may be gone. */
  @Override
  public void settleMovement(
      CanonicalMovementDispatch request,
      StreamObserver<CanonicalWorldMovementSettlement> observer) {
    execute(
        request,
        observer,
        move -> {
          var settlement =
              CanonicalWorldMovementSettlement.newBuilder()
                  .setSchemaVersion(1)
                  .setEffectUuid(move.effectId().toString())
                  .setRequestDigest(move.requestDigest());
          movement
              .settle(move)
              .ifPresentOrElse(
                  found -> settlement.setApplied(receipt(found)),
                  () -> settlement.setExcluded(true));
          return Optional.of(settlement.build());
        });
  }

  private <T> void execute(
      CanonicalMovementDispatch request,
      StreamObserver<T> observer,
      Function<Move, Optional<T>> operation) {
    if (!hasGameSessionPeer()) {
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

    final Optional<T> answer;
    try {
      answer = operation.apply(move);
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
    if (answer.isEmpty()) {
      observer.onError(Status.NOT_FOUND.asRuntimeException());
      return;
    }
    observer.onNext(answer.orElseThrow());
    observer.onCompleted();
  }

  private static CanonicalWorldMovementReceipt receipt(Receipt receipt) {
    return CanonicalWorldMovementReceipt.newBuilder()
        .setSchemaVersion(1)
        .setEffectUuid(receipt.effectId().toString())
        .setRequestDigest(receipt.requestDigest())
        .setToRoomInstanceId(receipt.destination().roomInstanceId())
        .setToLocationVersion(receipt.destination().version())
        .build();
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

  private boolean hasGameSessionPeer() {
    var peer = GrpcPeerIdentity.current();
    return peer != null
        && GAME_SESSION.equals(peer.service())
        && namespace.equals(peer.namespace())
        && ("spiffe://firemud/ns/" + namespace + "/sa/" + GAME_SESSION).equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext();
  }

  private static UUID uuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value) || uuid.equals(new UUID(0, 0))) {
      throw new IllegalArgumentException("Expected a non-nil canonical UUID");
    }
    return uuid;
  }
}
