package net.firedevops.firemud.gamelogic.service;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.HashSet;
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

/** Both gRPC futures start before either wait. The one room correction shares the same deadline. */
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
    if (request.getOthers() < 0
        || !request.getUnknownFields().asMap().isEmpty()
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
    var floor = request.getFloor();
    for (int attempt = 0; attempt < 2; attempt++) {
      var roomRead =
          LookRead.newBuilder()
              .setPlayer(request.getPlayer())
              .setFloor(floor)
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
            entity.apply(
                ReadLookEntitiesRequest.newBuilder().setRead(entityRead).build(), deadline);
        try {
          var response = await(room, deadline);
          if (!response.getUnknownFields().asMap().isEmpty()) {
            throw Status.FAILED_PRECONDITION.asRuntimeException();
          }
          if (response.hasCorrectedRoomInstanceId()) {
            long corrected = response.getCorrectedRoomInstanceId();
            if (attempt != 0 || corrected <= 0 || corrected == floor.getRoomInstanceId()) {
              throw Status.FAILED_PRECONDITION.asRuntimeException();
            }
            floor = floor.toBuilder().setRoomInstanceId(corrected).build();
            continue;
          }
          return compose(request, roomRead, entityRead, response.getRoom(), contents, deadline);
        } finally {
          contents.cancel(true);
        }
      } finally {
        room.cancel(true);
      }
    }
    throw Status.FAILED_PRECONDITION.asRuntimeException();
  }

  private ResolveRegionLookResponse compose(
      ResolveRegionLookRequest request,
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
        .setLook(
            result.toBuilder()
                .setLongDescription(
                    describe(
                        request, floor.getRoomInstanceId(), result.getLongDescription(), entities)))
        .setWorld(view.getProof())
        .setEntity(entities.getProof())
        .build();
  }

  private static String describe(
      ResolveRegionLookRequest request,
      long room,
      String description,
      ReadLookEntitiesResponse entities) {
    var lines = new ArrayList<String>();
    if (!description.isEmpty()) lines.add(description);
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
    if (!ground.isEmpty()) lines.add("On the ground: " + RegionalWords.join(ground, "and") + ".");
    // The original connection snapshot must never follow a World correction into a different room.
    if (room == request.getFloor().getRoomInstanceId()) {
      var seen = new HashSet<String>();
      var names = new ArrayList<String>();
      long extra = request.getOthers();
      seen.add(request.getPlayer().getCharacterId());
      for (var actor : request.getActorsList()) {
        if (actor.getRoomInstanceId() != room
            || actor.getCharacterId().isEmpty()
            || !seen.add(actor.getCharacterId())) continue;
        if (names.size() < 20)
          names.add(RegionalWords.playerName(actor.getName()) + (actor.getAway() ? " (away)" : ""));
        else extra++;
      }
      if (extra > 0) names.add(extra + (extra == 1 ? " other" : " others"));
      if (!names.isEmpty())
        lines.add(
            RegionalWords.join(names, "and")
                + (names.size() == 1 && extra <= 1 ? " is here." : " are here."));
    }
    return String.join("\n", lines);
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
