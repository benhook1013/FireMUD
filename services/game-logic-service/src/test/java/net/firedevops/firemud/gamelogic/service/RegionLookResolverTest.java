package net.firedevops.firemud.gamelogic.service;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.LookContents;
import net.firedevops.firemud.entitymanagement.v1.LookGround;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomExitSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RegionLookResolverTest {
  private final LookAggregationService projection =
      new LookAggregationService(null, null, new LookResultRenderer());
  private final List<LookRead> rooms = new ArrayList<>();
  private final List<LookRead> contents = new ArrayList<>();
  private final List<Deadline> deadlines = new ArrayList<>();

  @Test
  void startsBothReadsBeforeWaitingAndKeepsIndependentVersionsAndThePreviousText() {
    var first = new CompletableFuture<ReadLookRoomResponse>();
    var resolver =
        resolver(
            (request, deadline) -> {
              rooms.add(request.getRead());
              assertThat(request.getPreferredLocale()).isEqualTo("en-NZ");
              deadlines.add(deadline);
              return first;
            },
            (request, deadline) -> {
              contents.add(request.getRead());
              deadlines.add(deadline);
              first.complete(room(rooms.getFirst()));
              return completedFuture(entities(request.getRead()));
            },
            projection);
    var response = resolver.resolve(LOOK.toBuilder().setPreferredLocale("en-NZ").build());
    assertThat(rooms).containsExactly(read(LOOK));
    assertThat(contents).containsExactly(read(LOOK).toBuilder().setWork(LOOK.getEntity()).build());
    assertThat(deadlines).hasSize(2).containsOnly(deadlines.getFirst());
    assertThat(response.getWorld().getAppliedWorkTick()).isEqualTo(8);
    assertThat(response.getEntity().getAppliedWorkTick()).isEqualTo(3);
    assertThat(response.getEntity().getServedThroughTick()).isEqualTo(9);
    var look = response.getLook();
    assertThat(look.getWorldSnapshotId()).isEqualTo("world-8");
    assertThat(look.getEntitySnapshotId()).isEqualTo("entity-3");
    assertThat(look.getLookSnapshotId()).contains("world-8", "entity-3");
    assertThat(look.getRoomInstance().getRoomInstanceId()).isEqualTo("R-101");
    assertThat(look.getRoomName()).isEqualTo("Mill Pond");
    assertThat(look.getLongDescription()).isEqualTo("Still water.");
    assertThat(look.getExitsList())
        .singleElement()
        .satisfies(exit -> {
          assertThat(exit.getLabel()).isEqualTo("north");
          assertThat(exit.getTargetRoomInstanceId()).isEqualTo("R-102");
        });
  }

  @Test
  void lookShowsAuthoredLinesAndExamineGetsSubjectsFromTheSameReads() {
    var subject =
        net.firedevops.firemud.entitymanagement.v1.RoomSubject.newBuilder()
            .setName("A miller")
            .addNames("miller")
            .setLook("A miller waits.")
            .setExamine("Her coat is dusty.")
            .build();
    var resolver =
        resolver(
            (request, deadline) -> completedFuture(room(request.getRead())),
            (request, deadline) ->
                completedFuture(
                    entities(request.getRead()).toBuilder().addSubjects(subject).build()),
            projection);
    var ordinary = resolver.resolve(LOOK);
    assertThat(ordinary.getRoomDetailsList()).containsExactly("A miller waits.");
    assertThat(ordinary.getSubjectsList()).isEmpty();
    var inspecting = resolver.resolve(LOOK.toBuilder().setInspect(true).build());
    assertThat(inspecting.getSubjectsList()).containsExactly(subject);
    assertThat(inspecting.getEntity()).isEqualTo(ordinary.getEntity());
  }

  @Test
  void returnsOnlyTheCorrectedRoomAfterOnePairOfReads() {
    var discarded = new CompletableFuture<ReadLookEntitiesResponse>();
    var resolver =
        resolver(
            (request, deadline) -> {
              rooms.add(request.getRead());
              return completedFuture(correction(102));
            },
            (request, deadline) -> {
              contents.add(request.getRead());
              return discarded;
            },
            projection);
    assertThat(resolver.resolve(LOOK))
        .isEqualTo(ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(102).build());
    assertThat(discarded.isCancelled()).isTrue();
    assertThat(rooms).hasSize(1);
    assertThat(contents).hasSize(1);
  }

  @Test
  void refusesACorrectionThatNamesNoOtherRoom() {
    for (long room : new long[] {0, -1, 101}) {
      refused(
          resolver(
              (r, d) -> completedFuture(correction(room)),
              (r, d) -> completedFuture(entities(r.getRead())),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
  }

  @Test
  void refusesAnUnscopedActorOrIncompleteSpanBeforeCallingEitherService() {
    var resolver =
        resolver(
            (request, deadline) -> {
              throw new AssertionError();
            },
            (request, deadline) -> {
              throw new AssertionError();
            },
            projection);
    for (var request :
        List.of(
            LOOK.toBuilder().setPlayer(LOOK.getPlayer().toBuilder().setAccountId("1")),
            LOOK.toBuilder().setPlayer(LOOK.getPlayer().toBuilder().clearSessionId()),
            LOOK.toBuilder()
                .setPlayer(LOOK.getPlayer().toBuilder().setTenantId(LOOK.getPlayer().getRealmId())),
            LOOK.toBuilder().setFloor(LOOK.getFloor().toBuilder().clearCommittedTick()),
            LOOK.toBuilder().setWorld(LOOK.getWorld().toBuilder().setLastWorkTick(10)),
            LOOK.toBuilder()
                .setEntity(LOOK.getEntity().toBuilder().setNoLaterWorkThroughTick(8)))) {
      refused(resolver, request.build(), Status.Code.INVALID_ARGUMENT);
    }
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> resolver.resolve(LOOK)).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void rejectsMixedScopesMissingVersionsAndUnprovenWork() {
    var good = room(read(LOOK)).getRoom();
    var proof = good.getProof();
    for (var wrong :
        List.of(
            good.toBuilder().setProof(proof.toBuilder().setAppliedWorkTick(7)),
            good.toBuilder().setProof(proof.toBuilder().clearComponentVersion()),
            good.toBuilder().setProof(proof.toBuilder().setServedThroughTick(8)),
            good.toBuilder().setSnapshot(good.getSnapshot().toBuilder().setRoomInstanceId("R-102")),
            good.toBuilder().setSnapshot(good.getSnapshot().toBuilder().setGameInstanceId("other")),
            good.toBuilder()
                .setSnapshot(good.getSnapshot().toBuilder().setWorldSnapshotId("other")))) {
      refused(
          resolver(
              (r, d) -> completedFuture(ReadLookRoomResponse.newBuilder().setRoom(wrong).build()),
              (r, d) -> completedFuture(entities(r.getRead())),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
    var other = LOOK.getFloor().toBuilder().setRegionEpoch(2);
    var seen = entities(read(LOOK).toBuilder().setWork(LOOK.getEntity()).build());
    for (var wrong :
        List.of(
            seen.getProof().toBuilder().setFloor(other),
            seen.getProof().toBuilder().setAppliedWorkTick(2),
            seen.getProof().toBuilder().setFloor(other.setRegionEpoch(1).setRoomInstanceId(102)))) {
      refused(
          resolver(
              (r, d) -> completedFuture(room(r.getRead())),
              (r, d) -> completedFuture(seen.toBuilder().setProof(wrong).build()),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
  }

  @Test
  void failureDoesNotLeakProviderDetailsAndCancelsTheOtherRead() {
    var outstanding = new CompletableFuture<ReadLookEntitiesResponse>();
    var resolver =
        resolver(
            (r, d) ->
                CompletableFuture.failedFuture(
                    Status.UNAVAILABLE.withDescription("source").asRuntimeException()),
            (r, d) -> outstanding,
            projection);
    refused(resolver, LOOK, Status.Code.UNAVAILABLE);
    assertThat(outstanding.isCancelled()).isTrue();
  }

  @Test
  void cannotOutliveTheCaller() {
    var outstanding = new CompletableFuture<ReadLookRoomResponse>();
    var resolver =
        resolver(
            (r, d) -> outstanding, (r, d) -> completedFuture(entities(r.getRead())), projection);
    try (var timer = Executors.newSingleThreadScheduledExecutor();
        var context = Context.current().withDeadlineAfter(100, TimeUnit.MILLISECONDS, timer)) {
      context.run(() -> refused(resolver, LOOK, Status.Code.DEADLINE_EXCEEDED));
    }
    assertThat(outstanding.isCancelled()).isTrue();
  }

  private static void refused(
      RegionLookResolver resolver, ResolveRegionLookRequest request, Status.Code code) {
    assertThatThrownBy(() -> resolver.resolve(request))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure -> {
              assertThat(failure.getStatus().getCode()).isEqualTo(code);
              assertThat(failure.getStatus().getDescription()).isNull();
            });
  }

  @Test
  void listsTheThingsLyingHere() {
    var lamp =
        ItemFact.newBuilder()
            .setKind(ItemKind.newBuilder().setName("a brass lamp").setPlural("brass lamps"))
            .setHolder(ItemFact.Holder.HOLDER_GROUND)
            .setQuantity(1)
            .build();
    var coins =
        lamp.toBuilder()
            .setKind(ItemKind.newBuilder().setName("a copper coin").setPlural("copper coins"))
            .setQuantity(12)
            .build();
    var resolver =
        resolver(
            (query, limit) -> completedFuture(room(query.getRead())),
            (query, limit) ->
                completedFuture(
                    entities(query.getRead()).toBuilder().addItems(lamp).addItems(coins).build()),
            projection);
    assertThat(resolver.resolve(LOOK).getLook().getLongDescription()).isEqualTo("Still water.");
    assertThat(resolver.resolve(LOOK).getLook().getGround())
        .isEqualTo("On the ground: a brass lamp and 12 copper coins.");
  }

  @Test
  void privatePossessionsNeverAppearOnTheGround() {
    var privateItem =
        resolver(
            (query, limit) -> completedFuture(room(query.getRead())),
            (query, limit) ->
                completedFuture(
                    entities(query.getRead()).toBuilder()
                        .addItems(
                            ItemFact.newBuilder()
                                .setHolder(ItemFact.Holder.HOLDER_CARRIED)
                                .setQuantity(1)
                                .setKind(
                                    ItemKind.newBuilder()
                                        .setName("a brass lamp")
                                        .setPlural("brass lamps")))
                        .build()),
            projection);
    refused(privateItem, LOOK, Status.Code.FAILED_PRECONDITION);
  }

  @Test
  void aTinyAnswerBudgetKeepsPositionsAndOnlyCompleteAnswers() {
    var empty = ResolveRegionLookResponse.getDefaultInstance();
    var smaller = ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(101).build();
    var larger = ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(300).build();
    var expected =
        ResolveRegionLooksResponse.newBuilder()
            .addAnswers(empty)
            .addAnswers(smaller)
            .addAnswers(empty)
            .build();
    int emptyBytes =
        ResolveRegionLooksResponse.newBuilder()
            .addAnswers(empty)
            .addAnswers(empty)
            .addAnswers(empty)
            .build()
            .getSerializedSize();
    int remaining = expected.getSerializedSize() - emptyBytes;
    var response = ResolveRegionLooksResponse.newBuilder();
    remaining = RegionLookResolver.appendBoundedAnswer(response, larger, remaining);
    remaining = RegionLookResolver.appendBoundedAnswer(response, smaller, remaining);
    remaining = RegionLookResolver.appendBoundedAnswer(response, smaller, remaining);
    assertThat(remaining).isZero();
    assertThat(response.build()).isEqualTo(expected);
  }

  @Test
  void aBatchKeepsItsOrderAndOnePlayersWrongEvidenceSpoilsNobodyElse() {
    var looks = new ArrayList<ResolveRegionLookRequest>();
    for (int n = 0; n < 5; n++) {
      looks.add(
          LOOK.toBuilder()
              .setPlayer(
                  LOOK.getPlayer().toBuilder()
                      .setCharacterId(java.util.UUID.randomUUID().toString()))
              .setFloor(LOOK.getFloor().toBuilder().setRoomInstanceId(n == 4 ? 202 : 101))
              .setPreferredLocale(n == 1 ? "mi" : "en-NZ")
              .build());
    }
    var lamp =
        ItemFact.newBuilder()
            .setKind(ItemKind.newBuilder().setName("a brass lamp").setPlural("brass lamps"))
            .setHolder(ItemFact.Holder.HOLDER_GROUND)
            .setQuantity(1);
    var resolver =
        batches(
            request -> {
              assertThat(request.getReadsList())
                  .extracting(ReadLookRoomRequest::getPreferredLocale)
                  .containsExactly("en-NZ", "mi", "en-NZ", "en-NZ", "en-NZ");
              var reads =
                  request.getReadsList().stream().map(ReadLookRoomRequest::getRead).toList();
              var wrong = room(reads.get(2)).getRoom().toBuilder();
              wrong.setProof(wrong.getProof().toBuilder().setAppliedWorkTick(7));
              return ReadLookRoomsResponse.newBuilder()
                  .addAnswers(room(reads.get(0)))
                  .addAnswers(correction(102))
                  .addAnswers(ReadLookRoomResponse.newBuilder().setRoom(wrong))
                  .addAnswers(ReadLookRoomResponse.getDefaultInstance())
                  .addAnswers(room(reads.get(4)))
                  .build();
            },
            request -> {
              var response =
                  ReadLookContentsResponse.newBuilder()
                      .addGrounds(LookGround.newBuilder().addItems(lamp))
                      .addGrounds(LookGround.getDefaultInstance());
              for (int n = 0; n < request.getReadsCount(); n++)
                response.addAnswers(
                    LookContents.newBuilder()
                        .setProof(entities(request.getReads(n)).getProof())
                        .setGround(n == 4 ? 1 : 0));
              return response.build();
            });
    var answers =
        resolver
            .resolveAll(ResolveRegionLooksRequest.newBuilder().addAllLooks(looks).build())
            .getAnswersList();
    assertThat(answers).hasSize(5);
    assertThat(answers.get(0).getLook().getGround()).isEqualTo("On the ground: a brass lamp.");
    assertThat(answers.get(1).getCorrectedRoomInstanceId()).isEqualTo(102);
    assertThat(answers.subList(2, 4)).containsOnly(ResolveRegionLookResponse.getDefaultInstance());
    assertThat(answers.get(4).getLook().getRoomInstance().getRoomInstanceId()).isEqualTo("R-202");
    assertThat(answers.get(4).getLook().getGround()).isEmpty();
  }

  @Test
  void batchLookShowsAuthoredLinesAndExamineGetsSubjectsFromTheSameGround() {
    var subject =
        net.firedevops.firemud.entitymanagement.v1.RoomSubject.newBuilder()
            .setName("A miller")
            .addNames("miller")
            .setLook("A miller waits.")
            .setExamine("Her coat is dusty.")
            .build();
    var inspecting =
        LOOK.toBuilder()
            .setPlayer(
                LOOK.getPlayer().toBuilder()
                    .setCharacterId(java.util.UUID.randomUUID().toString()))
            .setInspect(true)
            .build();
    var resolver =
        batches(
            request -> {
              var response = ReadLookRoomsResponse.newBuilder();
              for (var read : request.getReadsList()) response.addAnswers(room(read.getRead()));
              return response.build();
            },
            request -> {
              var response =
                  ReadLookContentsResponse.newBuilder()
                      .addGrounds(LookGround.newBuilder().addSubjects(subject));
              for (var read : request.getReadsList())
                response.addAnswers(
                    LookContents.newBuilder().setProof(entities(read).getProof()).setGround(0));
              return response.build();
            });
    var answers =
        resolver
            .resolveAll(
                ResolveRegionLooksRequest.newBuilder().addLooks(LOOK).addLooks(inspecting).build())
            .getAnswersList();
    assertThat(answers).hasSize(2);
    assertThat(answers.get(0).getRoomDetailsList()).containsExactly("A miller waits.");
    assertThat(answers.get(0).getSubjectsList()).isEmpty();
    assertThat(answers.get(1).getRoomDetailsList()).containsExactly("A miller waits.");
    assertThat(answers.get(1).getSubjectsList()).containsExactly(subject);
  }

  @Test
  void aBatchDoesNotTurnSharedCancellationDuringProjectionIntoAnEmptyAnswer() {
    try (var context = Context.current().withCancellation()) {
      var cancellingProjection = spy(projection);
      doAnswer(
              call -> {
                var result = call.callRealMethod();
                context.cancel(null);
                return result;
              })
          .when(cancellingProjection)
          .project(any(), any(), any());
      var resolver =
          batches(
              request ->
                  ReadLookRoomsResponse.newBuilder()
                      .addAnswers(room(request.getReads(0).getRead()))
                      .build(),
              request ->
                  ReadLookContentsResponse.newBuilder()
                      .addGrounds(LookGround.getDefaultInstance())
                      .addAnswers(
                          LookContents.newBuilder()
                              .setProof(entities(request.getReads(0)).getProof())
                              .setGround(0))
                      .build(),
              cancellingProjection);
      context.run(() ->
          assertThatThrownBy(() ->
                  resolver.resolveAll(
                      ResolveRegionLooksRequest.newBuilder().addLooks(LOOK).build()))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure -> {
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
                    assertThat(failure.getStatus().getDescription()).isNull();
                  }));
    }
  }

  @Test
  void aBatchStaysWithinOneRegionTickAndSixtyFourPlayers() {
    var resolver =
        batches(
            request -> {
              throw new AssertionError();
            },
            request -> {
              throw new AssertionError();
            });
    var elsewhere = LOOK.toBuilder();
    elsewhere.getFloorBuilder().setRegionEpoch(2);
    for (var looks :
        List.of(
            List.<ResolveRegionLookRequest>of(),
            java.util.Collections.nCopies(65, LOOK),
            List.of(LOOK, elsewhere.build()))) {
      assertThatThrownBy(() ->
              resolver.resolveAll(
                  ResolveRegionLooksRequest.newBuilder().addAllLooks(looks).build()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.INVALID_ARGUMENT));
    }
  }

  private static RegionLookResolver resolver(
      BiFunction<ReadLookRoomRequest, Deadline, Future<ReadLookRoomResponse>> world,
      BiFunction<ReadLookEntitiesRequest, Deadline, Future<ReadLookEntitiesResponse>> entity,
      LookAggregationService projection) {
    var sources = mock(RegionLookResolver.Sources.class);
    when(sources.room(any(), any()))
        .thenAnswer(call -> world.apply(call.getArgument(0), call.getArgument(1)));
    when(sources.entities(any(), any()))
        .thenAnswer(call -> entity.apply(call.getArgument(0), call.getArgument(1)));
    return new RegionLookResolver(sources, projection);
  }

  private RegionLookResolver batches(
      Function<ReadLookRoomsRequest, ReadLookRoomsResponse> world,
      Function<ReadLookContentsRequest, ReadLookContentsResponse> entity) {
    return batches(world, entity, projection);
  }

  private static RegionLookResolver batches(
      Function<ReadLookRoomsRequest, ReadLookRoomsResponse> world,
      Function<ReadLookContentsRequest, ReadLookContentsResponse> entity,
      LookAggregationService projection) {
    var sources = mock(RegionLookResolver.Sources.class);
    when(sources.rooms(any(), any()))
        .thenAnswer(call -> completedFuture(world.apply(call.getArgument(0))));
    when(sources.contents(any(), any()))
        .thenAnswer(call -> completedFuture(entity.apply(call.getArgument(0))));
    return new RegionLookResolver(sources, projection);
  }

  private static LookRead read(ResolveRegionLookRequest request) {
    return LookRead.newBuilder()
        .setFloor(request.getFloor())
        .setPlayer(request.getPlayer())
        .setWork(request.getWorld())
        .build();
  }

  private static ReadLookRoomResponse correction(long room) {
    return ReadLookRoomResponse.newBuilder().setCorrectedRoomInstanceId(room).build();
  }

  private static ReadLookRoomResponse room(LookRead read) {
    return ReadLookRoomResponse.newBuilder()
        .setRoom(
            LookRoomSnapshot.newBuilder()
                .setProof(RegionLookEvidence.proof(read, 8, "world-8"))
                .setSnapshot(
                    RoomSnapshot.newBuilder()
                        .setTenantId(read.getPlayer().getTenantId())
                        .setGameInstanceId(read.getPlayer().getGameInstanceId())
                        .setRoomInstanceId("R-" + read.getFloor().getRoomInstanceId())
                        .setRoomName("Mill Pond")
                        .setShortDescription("Still water.")
                        .setLongDescription("Still water.")
                        .setWorldSnapshotId("world-8")
                        .addExits(
                            RoomExitSnapshot.newBuilder()
                                .setLabel("north")
                                .setTargetRoomInstanceId("R-102"))))
        .build();
  }

  private static ReadLookEntitiesResponse entities(LookRead read) {
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(RegionLookEvidence.proof(read, 3, "entity-3"))
        .build();
  }
}
