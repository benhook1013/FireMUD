package net.firedevops.firemud.gamelogic.service.impl;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.entity.PreseededActorAssignmentReceiptShape;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookEntityClient;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookWorldClient;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomResponse;

/**
 * Combines World and Entity into LOOK for one admitted first-walk player, answered only to Game
 * Session. World is read again after Entity, so a player who moved meanwhile is refused rather than
 * shown a mixed view.
 */
public final class OrdinaryLookGrpcService
    extends OrdinaryLookServiceGrpc.OrdinaryLookServiceImplBase {
  private static final long MAX_SECONDS = 5;
  private final String namespace;
  private final OrdinaryLookWorldClient world;
  private final OrdinaryLookEntityClient entity;
  private final LookAggregationService look;

  public OrdinaryLookGrpcService(
      String namespace,
      OrdinaryLookWorldClient world,
      OrdinaryLookEntityClient entity,
      LookAggregationService look) {
    if (!FirstWalkWorkload.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Ordinary LOOK exists only in playable-dev");
    }
    this.namespace = namespace;
    this.world = Objects.requireNonNull(world, "world");
    this.entity = Objects.requireNonNull(entity, "entity");
    this.look = Objects.requireNonNull(look, "look");
  }

  @Override
  public void resolveOrdinaryLook(
      ResolveOrdinaryLookRequest request, StreamObserver<ResolveOrdinaryLookResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(
            GrpcPeerIdentity.current(), "game-session-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    LookResult view;
    try {
      view = resolve(request);
    } catch (StatusRuntimeException source) {
      observer.onError(Status.fromCode(source.getStatus().getCode()).asRuntimeException());
      return;
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(ResolveOrdinaryLookResponse.newBuilder().setLook(view).build());
    observer.onCompleted();
  }

  private LookResult resolve(ResolveOrdinaryLookRequest wire) {
    var request = wire.getRoom();
    var placement = request.getPlacement();
    if (!wire.hasRoom()
        || !wire.getUnknownFields().asMap().isEmpty()
        || request.getSchemaVersion() != 1
        || !request.getUnknownFields().asMap().isEmpty()
        || !request.hasPlacement()
        || placement.getSchemaVersion() != 1
        || !placement.getUnknownFields().asMap().isEmpty()
        || !placement.hasExpectedTarget()
        || placement.getExpectedTarget().hasFixturePolicySeal()
        || placement.hasPlayerCreatedOrigin()) {
      throw new IllegalArgumentException("An exact ordinary placement is required");
    }
    var deadline = Deadline.after(MAX_SECONDS, TimeUnit.SECONDS);
    var caller = Context.current().getDeadline();
    if (caller != null) deadline = deadline.minimum(caller);

    var first = world.read(request, deadline);
    var room = requireRoom(request, first);
    var actor = receiptRequest(placement);
    var ground =
        entity.read(
            ReadOrdinaryLookGroundRequest.newBuilder().setActor(actor).setRoom(room).build(),
            deadline);
    if (!ground.getEmptyGroundVerified()
        || !room.equals(ground.getRoom())
        || !ground.getUnknownFields().asMap().isEmpty()
        || !PreseededActorAssignmentReceiptShape.matches(actor, ground.getActor())
        || !first.equals(world.read(request, deadline))) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    return look.project(
        first.getSnapshot(),
        ListRoomEntitiesResponse.newBuilder()
            .setEntitySnapshotId(ground.getEntitySnapshotId())
            .build());
  }

  private static RoomInstanceRef requireRoom(
      ReadOrdinaryLookRoomRequest request, ReadOrdinaryLookRoomResponse response) {
    var placement = request.getPlacement();
    var target = placement.getExpectedTarget();
    var snapshot = response.getSnapshot();
    var room =
        RoomInstanceRef.newBuilder()
            .setTenantId(target.getCanonicalTenantUuid())
            .setGameInstanceId(target.getGameInstanceId())
            .setRoomInstanceId(snapshot.getRoomInstanceId())
            .build();
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !response.hasSnapshot()
        || !placement.getPlacementOperationUuid().equals(response.getPlacementOperationUuid())
        || !placement.getCharacterUuid().equals(response.getCharacterUuid())
        || !request.getOperationalRegionUuid().equals(response.getOperationalRegionUuid())
        || placement.getActiveLifecycleEpoch() != response.getLifecycleEpoch()
        || !room.getTenantId().equals(snapshot.getTenantId())
        || !room.getGameInstanceId().equals(snapshot.getGameInstanceId())
        || !room.getRoomInstanceId().matches("R-[1-9][0-9]{0,18}")) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    return room;
  }

  private static ReadPreseededActorAssignmentReceiptRequest receiptRequest(
      CanonicalInitialPlayerLocationRequest placement) {
    return ReadPreseededActorAssignmentReceiptRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(placement.getPlacementOperationUuid())
        .setAssignmentUuid(placement.getAssignmentUuid())
        .setCanonicalAccountUuid(placement.getCanonicalAccountUuid())
        .setCharacterUuid(placement.getCharacterUuid())
        .setIntentDigest(placement.getAssignmentIntentDigest())
        .setExpectedTarget(placement.getExpectedTarget())
        .build();
  }
}
