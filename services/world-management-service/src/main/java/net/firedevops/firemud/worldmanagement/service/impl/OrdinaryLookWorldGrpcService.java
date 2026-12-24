package net.firedevops.firemud.worldmanagement.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldPreparationStorageFailureStatus;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomResponse;
import org.jooq.exception.DataAccessException;
import org.springframework.transaction.TransactionException;

/** The current room of one admitted first-walk player, answered only to Game Logic. */
public final class OrdinaryLookWorldGrpcService
    extends OrdinaryLookWorldServiceGrpc.OrdinaryLookWorldServiceImplBase {
  private final String namespace;
  private final CanonicalInitialPlayerLocationService placements;
  private final RoomService rooms;

  public OrdinaryLookWorldGrpcService(
      String namespace, CanonicalInitialPlayerLocationService placements, RoomService rooms) {
    if (!FirstWalkWorkload.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Ordinary LOOK exists only in playable-dev");
    }
    this.namespace = namespace;
    this.placements = Objects.requireNonNull(placements, "placements");
    this.rooms = Objects.requireNonNull(rooms, "rooms");
  }

  @Override
  public void readOrdinaryLookRoom(
      ReadOrdinaryLookRoomRequest request, StreamObserver<ReadOrdinaryLookRoomResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(GrpcPeerIdentity.current(), "game-logic-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    ReadOrdinaryLookRoomResponse response;
    try {
      response = read(request);
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    } catch (StatusRuntimeException refused) {
      observer.onError(Status.fromCode(refused.getStatus().getCode()).asRuntimeException());
      return;
    } catch (DataAccessException | org.springframework.dao.DataAccessException storage) {
      observer.onError(
          Status.fromCode(WorldPreparationStorageFailureStatus.from(storage)).asRuntimeException());
      return;
    } catch (TransactionException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    } catch (RuntimeException rejected) {
      // Placement, registration or room evidence that is not exact and current.
      observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private ReadOrdinaryLookRoomResponse read(ReadOrdinaryLookRoomRequest request) {
    if (request.getSchemaVersion() != 1
        || !request.hasPlacement()
        || request.getPlacement().getSchemaVersion() != 1
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getPreferredLocale().length() > 128) {
      throw new IllegalArgumentException("An exact ordinary LOOK request is required");
    }
    UUID region = UUID.fromString(request.getOperationalRegionUuid());
    if (!region.toString().equals(request.getOperationalRegionUuid())) {
      throw new IllegalArgumentException("A canonical region is required");
    }
    var placement = request.getPlacement();
    var view =
        placements
            .readOrdinaryLookRoom(placement, region, request.getPreferredLocale(), rooms)
            .orElseThrow(Status.FAILED_PRECONDITION::asRuntimeException);
    String tenant = placement.getExpectedTarget().getCanonicalTenantUuid();
    String game = placement.getExpectedTarget().getGameInstanceId();
    String room = RuntimeRoomInstanceIds.canonical(view.current().location().roomInstanceId());
    return ReadOrdinaryLookRoomResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(placement.getPlacementOperationUuid())
        .setCharacterUuid(placement.getCharacterUuid())
        .setOperationalRegionUuid(view.current().operationalRegionId().toString())
        .setLifecycleEpoch(view.current().lifecycleEpoch())
        .setLocationVersion(view.current().location().version())
        .setSnapshot(
            WorldManagementGrpcService.projectRoomSnapshot(
                view.snapshot(), tenant, game, tenant + ":" + game + ":" + room))
        .build();
  }
}
