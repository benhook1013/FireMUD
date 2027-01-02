package net.firedevops.firemud.gamelogic.service;

import com.google.protobuf.CodedOutputStream;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.LookContents;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.gamelogic.region.RegionPlanningRpc;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.gamesession.v1.LookWorkSpan;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Both gRPC futures start before either wait. A room correction goes back to Game Session. */
public final class RegionLookResolver implements RegionPlanningRpc.RegionLook {
  // Keep the ordinary 4 MiB gRPC inbound ceiling. Reserve positional empty answers
  // before admitting any complete view; never truncate a proof or a rendered view.
  private static final int LOOK_ANSWER_BYTES = 4 * 1024 * 1024;
  private static final ResolveRegionLookResponse EMPTY_ANSWER =
      ResolveRegionLookResponse.getDefaultInstance();
  private static final int EMPTY_ANSWER_BYTES = answerBytes(EMPTY_ANSWER);

  /** World's and Entity's private reads, for one player or for everyone one batch moved. */
  public interface Sources {
    Future<ReadLookRoomResponse> room(ReadLookRoomRequest request, Deadline deadline);

    Future<ReadLookEntitiesResponse> entities(ReadLookEntitiesRequest request, Deadline deadline);

    Future<ReadLookRoomsResponse> rooms(ReadLookRoomsRequest request, Deadline deadline);

    Future<ReadLookContentsResponse> contents(ReadLookContentsRequest request, Deadline deadline);
  }

  private final Sources sources;
  private final LookAggregationService projection;

  public RegionLookResolver(Sources sources, LookAggregationService projection) {
    this.sources = Objects.requireNonNull(sources);
    this.projection = Objects.requireNonNull(projection);
  }

  @Override
  public ResolveRegionLookResponse resolve(ResolveRegionLookRequest request) {
    requireRequest(request);
    var deadline = deadline();
    var roomRead = read(request, request.getWorld());
    var entityRead = read(request, request.getEntity());
    RegionLookEvidence.requireRead(roomRead);
    RegionLookEvidence.requireRead(entityRead);
    checkTime(deadline);
    var room = sources.room(roomRequest(request), deadline);
    try {
      var contents =
          sources.entities(
              ReadLookEntitiesRequest.newBuilder().setRead(entityRead).build(), deadline);
      try {
        return answer(request, await(room, deadline), () -> await(contents, deadline), deadline);
      } finally {
        contents.cancel(true);
      }
    } finally {
      room.cancel(true);
    }
  }

  /** One player's missing or wrong evidence leaves only that player's answer empty. */
  @Override
  public ResolveRegionLooksResponse resolveAll(ResolveRegionLooksRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty())
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    var looks = request.getLooksList();
    looks.forEach(RegionLookResolver::requireRequest);
    var deadline = deadline();
    var entityReads = looks.stream().map(look -> read(look, look.getEntity())).toList();
    RegionLookEvidence.requireReads(
        looks.stream().map(look -> read(look, look.getWorld())).toList());
    RegionLookEvidence.requireReads(entityReads);
    checkTime(deadline);
    var rooms =
        sources.rooms(
            ReadLookRoomsRequest.newBuilder()
                .addAllReads(looks.stream().map(RegionLookResolver::roomRequest).toList())
                .build(),
            deadline);
    try {
      var contents =
          sources.contents(
              ReadLookContentsRequest.newBuilder().addAllReads(entityReads).build(), deadline);
      try {
        var seen = await(rooms, deadline);
        var lying = await(contents, deadline);
        if (!seen.getUnknownFields().asMap().isEmpty()
            || !lying.getUnknownFields().asMap().isEmpty()
            || seen.getAnswersCount() != looks.size()
            || lying.getAnswersCount() != looks.size()) {
          throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        var response = ResolveRegionLooksResponse.newBuilder();
        int remainingAnswerBytes = LOOK_ANSWER_BYTES - EMPTY_ANSWER_BYTES * looks.size();
        for (int n = 0; n < looks.size(); n++) {
          checkTime(deadline);
          var here = lying.getAnswers(n);
          ResolveRegionLookResponse answer;
          try {
            answer =
                answer(looks.get(n), seen.getAnswers(n), () -> entities(here, lying), deadline);
          } catch (StatusRuntimeException noView) {
            answer = ResolveRegionLookResponse.getDefaultInstance();
          }
          // A per-player evidence refusal is local, but a batch deadline or
          // caller cancellation must not become an empty successful answer.
          checkTime(deadline);
          remainingAnswerBytes = appendBoundedAnswer(response, answer, remainingAnswerBytes);
        }
        return response.build();
      } finally {
        contents.cancel(true);
      }
    } finally {
      rooms.cancel(true);
    }
  }

  // remainingBytes excludes one reserved empty answer for every request position.
  // A complete answer consumes only its additional bytes, leaving later positions intact.
  static int appendBoundedAnswer(
      ResolveRegionLooksResponse.Builder response,
      ResolveRegionLookResponse answer,
      int remainingBytes) {
    int additional = answerBytes(answer) - EMPTY_ANSWER_BYTES;
    if (additional < 0 || additional > remainingBytes) {
      response.addAnswers(EMPTY_ANSWER);
      return remainingBytes;
    }
    response.addAnswers(answer);
    return remainingBytes - additional;
  }

  private static int answerBytes(ResolveRegionLookResponse answer) {
    return CodedOutputStream.computeMessageSize(
        ResolveRegionLooksResponse.ANSWERS_FIELD_NUMBER, answer);
  }

  private static ReadLookEntitiesResponse entities(
      LookContents here, ReadLookContentsResponse contents) {
    if (!here.getUnknownFields().asMap().isEmpty()
        || here.getGround() < 0
        || here.getGround() >= contents.getGroundsCount())
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    var ground = contents.getGrounds(here.getGround());
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(here.getProof())
        .addAllItems(ground.getItemsList())
        .addAllSubjects(ground.getSubjectsList())
        .setUnknownFields(ground.getUnknownFields())
        .build();
  }

  private static void requireRequest(ResolveRegionLookRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()
        || request.getPreferredLocale().length() > 128) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
  }

  private static Deadline deadline() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("LOOK cannot hold a transaction during fan-out");
    }
    Deadline caller = Context.current().getDeadline();
    Deadline limit = Deadline.after(2, TimeUnit.SECONDS);
    return caller == null ? limit : limit.minimum(caller);
  }

  private static LookRead read(ResolveRegionLookRequest request, LookWorkSpan work) {
    return LookRead.newBuilder()
        .setPlayer(request.getPlayer())
        .setFloor(request.getFloor())
        .setWork(work)
        .build();
  }

  private static ReadLookRoomRequest roomRequest(ResolveRegionLookRequest request) {
    return ReadLookRoomRequest.newBuilder()
        .setRead(read(request, request.getWorld()))
        .setPreferredLocale(request.getPreferredLocale())
        .build();
  }

  private ResolveRegionLookResponse answer(
      ResolveRegionLookRequest request,
      ReadLookRoomResponse response,
      Supplier<ReadLookEntitiesResponse> contents,
      Deadline deadline) {
    if (!response.getUnknownFields().asMap().isEmpty()) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    if (response.hasCorrectedRoomInstanceId()) {
      long corrected = response.getCorrectedRoomInstanceId();
      if (corrected <= 0 || corrected == request.getFloor().getRoomInstanceId()) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
      return ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(corrected).build();
    }
    return compose(
        read(request, request.getWorld()),
        read(request, request.getEntity()),
        response.getRoom(),
        contents,
        request.getInspect(),
        deadline);
  }

  private ResolveRegionLookResponse compose(
      LookRead roomRead,
      LookRead entityRead,
      LookRoomSnapshot view,
      Supplier<ReadLookEntitiesResponse> contents,
      boolean inspect,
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
    var entities = contents.get();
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
    var details = result.toBuilder().setGround(ground(entities));
    var response = ResolveRegionLookResponse.newBuilder();
    for (var subject : entities.getSubjectsList()) {
      if (!subject.getUnknownFields().asMap().isEmpty() || subject.getName().isBlank())
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      if (!subject.getLook().isEmpty()) response.addRoomDetails(subject.getLook());
      if (inspect) response.addSubjects(subject);
    }
    return response
        .setLook(details)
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
