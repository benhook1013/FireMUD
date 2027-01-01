package net.firedevops.firemud.gamelogic.service;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Both gRPC futures start before either wait. A room correction goes back to Game Session. */
public final class RegionLookResolver {
  private final BiFunction<ReadLookRoomRequest, Deadline, Future<ReadLookRoomResponse>> world;
  private final BiFunction<ReadLookEntitiesRequest, Deadline, Future<ReadLookEntitiesResponse>>
      entity;
  private final LookAggregationService projection;

  public RegionLookResolver(
      BiFunction<ReadLookRoomRequest, Deadline, Future<ReadLookRoomResponse>> world,
      BiFunction<ReadLookEntitiesRequest, Deadline, Future<ReadLookEntitiesResponse>> entity,
      LookAggregationService projection) {
    this.world = Objects.requireNonNull(world);
    this.entity = Objects.requireNonNull(entity);
    this.projection = Objects.requireNonNull(projection);
  }

  public ResolveRegionLookResponse resolve(ResolveRegionLookRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()
        || request.getPreferredLocale().length() > 128) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("LOOK cannot hold a transaction during fan-out");
    }
    Deadline caller = Context.current().getDeadline();
    Deadline limit = Deadline.after(2, TimeUnit.SECONDS);
    Deadline deadline = caller == null ? limit : limit.minimum(caller);
    var roomRead =
        LookRead.newBuilder()
            .setPlayer(request.getPlayer())
            .setFloor(request.getFloor())
            .setWork(request.getWorld())
            .build();
    var entityRead = roomRead.toBuilder().setWork(request.getEntity()).build();
    RegionLookEvidence.requireRead(roomRead);
    RegionLookEvidence.requireRead(entityRead);
    checkTime(deadline);
    var room =
        world.apply(
            ReadLookRoomRequest.newBuilder()
                .setRead(roomRead)
                .setPreferredLocale(request.getPreferredLocale())
                .build(),
            deadline);
    try {
      var contents =
          entity.apply(ReadLookEntitiesRequest.newBuilder().setRead(entityRead).build(), deadline);
      try {
        var response = await(room, deadline);
        if (!response.getUnknownFields().asMap().isEmpty()) {
          throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        if (response.hasCorrectedRoomInstanceId()) {
          long corrected = response.getCorrectedRoomInstanceId();
          if (corrected <= 0 || corrected == request.getFloor().getRoomInstanceId()) {
            throw Status.FAILED_PRECONDITION.asRuntimeException();
          }
          return ResolveRegionLookResponse.newBuilder()
              .setCorrectedRoomInstanceId(corrected)
              .build();
        }
        return compose(roomRead, entityRead, response.getRoom(), contents, deadline);
      } finally {
        contents.cancel(true);
      }
    } finally {
      room.cancel(true);
    }
  }

  private ResolveRegionLookResponse compose(
      LookRead roomRead,
      LookRead entityRead,
      LookRoomSnapshot view,
      Future<ReadLookEntitiesResponse> contents,
      Deadline deadline) {
    var floor = roomRead.getFloor();
    var snapshot = view.getSnapshot();
    RegionLookEvidence.requireProof(roomRead, view.getProof());
    if (!view.getUnknownFields().asMap().isEmpty()
        || !snapshot.getUnknownFields().asMap().isEmpty()
        || !snapshot.getTenantId().equals(floor.getRegion().getTenantId())
        || !snapshot.getGameInstanceId().equals(floor.getRegion().getGameInstanceId())
        || !snapshot.getRoomInstanceId().equals("R-" + floor.getRoomInstanceId())
        || !snapshot.getWorldSnapshotId().equals(view.getProof().getComponentVersion())) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    var entities = await(contents, deadline);
    RegionLookEvidence.requireProof(entityRead, entities.getProof());
    // Numeric ground entries have no regional item identity.
    if (!entities.getUnknownFields().asMap().isEmpty() || entities.getGroundCount() != 0) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    String entityId = entities.getProof().getComponentVersion();
    var region = floor.getRegion();
    String viewId =
        String.join(
            ":",
            region.getTenantId(),
            region.getGameInstanceId(),
            region.getRegionId(),
            Long.toString(floor.getRegionEpoch()),
            Long.toString(floor.getCommittedTick()),
            Long.toString(floor.getRoomInstanceId()),
            Integer.toString(snapshot.getWorldSnapshotId().length()),
            snapshot.getWorldSnapshotId(),
            entityId);
    var result =
        projection.project(
            snapshot,
            ListRoomEntitiesResponse.newBuilder()
                .setEntitySnapshotId(entityId)
                .addAllEntities(entities.getEntitiesList())
                .build(),
            viewId);
    checkTime(deadline);
    return ResolveRegionLookResponse.newBuilder()
        .setLook(result.toBuilder().setGround(ground(entities)))
        .setWorld(view.getProof())
        .setEntity(entities.getProof())
        .build();
  }

  private static String ground(ReadLookEntitiesResponse entities) {
    var ground = new ArrayList<String>();
    for (var item : entities.getItemsList()) {
      var kind = item.getKind();
      if (item.getHolder() != ItemFact.Holder.HOLDER_GROUND
          || item.getQuantity() <= 0
          || !item.getWornWhere().isEmpty()
          || !item.getContainerId().isEmpty()
          || !item.getUnknownFields().asMap().isEmpty()
          || !kind.getUnknownFields().asMap().isEmpty()
          || kind.getName().isBlank()
          || kind.getPlural().isBlank()) throw Status.FAILED_PRECONDITION.asRuntimeException();
      ground.add(RegionalWords.item(kind.getName(), kind.getPlural(), item.getQuantity()));
    }
    return ground.isEmpty() ? "" : "On the ground: " + RegionalWords.join(ground, "and") + ".";
  }

  private static void checkTime(Deadline deadline) {
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    if (Context.current().isCancelled()) throw Status.CANCELLED.asRuntimeException();
  }

  private static <T> T await(Future<T> future, Deadline deadline) {
    checkTime(deadline);
    try {
      return future.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw Status.CANCELLED.asRuntimeException();
    } catch (TimeoutException expired) {
      throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    } catch (CancellationException cancelled) {
      throw Status.CANCELLED.asRuntimeException();
    } catch (ExecutionException unavailable) {
      throw Status.fromCode(Status.fromThrowable(unavailable.getCause()).getCode())
          .asRuntimeException();
    }
  }
}
