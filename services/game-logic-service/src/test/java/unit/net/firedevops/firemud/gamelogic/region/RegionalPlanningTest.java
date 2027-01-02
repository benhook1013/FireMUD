package net.firedevops.firemud.gamelogic.region;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.firedevops.firemud.common.command.RegionCommandExamples.GET_LAMP;
import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.PICKUP;
import static net.firedevops.firemud.common.command.RegionCommandExamples.ROUTE;
import static net.firedevops.firemud.common.command.RegionCommandExamples.TURN;
import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.gamelogic.region.ItemPlannerTest.LAMP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFacts;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RegionalPlanningTest {
  private static final ConnectedActor ASH =
      ConnectedActor.newBuilder()
          .setCharacterId(NORTH.getPlayer().getCharacterId())
          .setRoomInstanceId(101)
          .setName("Ash")
          .build();
  private static final ConnectedActor BRYN =
      ASH.toBuilder()
          .setName("Bryn")
          .setCharacterId(GET_LAMP.getPlayer().getCharacterId())
          .setAway(true)
          .build();

  private static PickedMove speech(Kind kind, String target) {
    return NORTH.toBuilder()
        .clearDirection()
        .setPlace(GET_LAMP.getPlace())
        .setAction(PlayerAction.newBuilder().setKind(kind).setTarget(target).setText("hello"))
        .build();
  }

  private static MovePlan speak(Kind kind, String target, List<ConnectedActor> actors) {
    var planner =
        new MovePlanner(
            query -> {
              throw new AssertionError();
            },
            region -> {
              throw new AssertionError();
            });
    var request =
        PlanMovesRequest.newBuilder()
            .setTurn(TURN)
            .addMoves(speech(kind, target))
            .addAllActors(actors)
            .build();
    var plan = planner.plan(request).getPlans(0);
    assertThat(plan.getPresentation().getText()).isEmpty();
    assertThat(plan.getPresentation().getKind()).isEqualTo(commandName(kind));
    assertThat(plan.hasStepDelayMs()).isFalse();
    return plan;
  }

  @Test
  void tellAndWhisperUseVisibleNamesOnlyAndNeverExposeAMissingTarget() {
    var remote = BRYN.toBuilder().setRoomInstanceId(102).build();
    var here = List.of(ASH, BRYN);
    var there = List.of(ASH, remote);
    var whisper = speak(Kind.KIND_WHISPER, "bRYn", here);
    assertThat(whisper.getSpeech().getListenersList()).containsExactly(BRYN.getCharacterId());
    assertThat(whisper.getPresentation().getTarget()).isEqualTo("Bryn");
    assertThat(whisper.getPresentation().getAway()).isTrue();
    assertThat(speak(Kind.KIND_TELL, "Bryn", there).getSpeech()).isEqualTo(whisper.getSpeech());
    assertThat(speak(Kind.KIND_WHISPER, "Bryn", there).getRefusalReason())
        .isEqualTo("NO_LOCAL_PERSON");
    assertThat(speak(Kind.KIND_SAY, "", there).getSpeech().getListenersCount()).isZero();
    // Names fold as they do in the name lookup, where a dotless i is another letter.
    var iris = BRYN.toBuilder().setName("Iris").build();
    assertThat(speak(Kind.KIND_WHISPER, "iRIS", List.of(ASH, iris)).hasSpeech()).isTrue();
    assertThat(speak(Kind.KIND_WHISPER, "\u0131r\u0131s", List.of(ASH, iris)).getRefusalReason())
        .isEqualTo("NO_LOCAL_PERSON");
    var hidden = speak(Kind.KIND_TELL, "Bryn", List.of(ASH));
    assertThat(hidden.getRefusalReason()).isEqualTo("NO_WORLD_PERSON");
    assertThat(hidden.hasSpeech()).isFalse();
    assertThat(hidden.getPresentation().getTarget()).isEmpty();
    assertThat(hidden.getPresentation().getAway()).isFalse();
    for (var kind : List.of(Kind.KIND_TELL, Kind.KIND_WHISPER)) {
      assertThat(speak(kind, "ASH", here).getRefusalReason()).isEqualTo("MUTTER");
      var duplicate = BRYN.toBuilder().setCharacterId(UUID.randomUUID().toString()).build();
      assertThat(speak(kind, "Bryn", List.of(ASH, BRYN, duplicate)).hasSpeech()).isFalse();
    }
  }

  @Test
  void roomSpeechIsAllOrNothingAtNinetyNineOtherPlayers() {
    var actors = new ArrayList<>(List.of(ASH));
    for (int i = 0; i < 99; i++)
      actors.add(BRYN.toBuilder().setCharacterId(UUID.randomUUID().toString()).build());
    var plan = speak(Kind.KIND_SAY, "", actors);
    assertThat(plan.getSpeech().getListenersList())
        .hasSize(99)
        .doesNotContain(ASH.getCharacterId());
    actors.add(BRYN);
    assertThat(speak(Kind.KIND_SAY, "", actors).getRefusalReason()).isEqualTo("TOO_MANY_LISTENERS");
  }

  private static PlanMovesRequest mixed() {
    var actor = ASH.toBuilder().setCharacterId(UUID.randomUUID().toString()).build();
    var say =
        speech(Kind.KIND_SAY, "").toBuilder()
            .setCommandId("019d22d0-8000-789a-8152-bb3a0aa51645")
            .setPlayer(NORTH.getPlayer().toBuilder().setCharacterId(actor.getCharacterId()));
    return PlanMovesRequest.newBuilder()
        .setTurn(TURN)
        .addMoves(GET_LAMP)
        .addMoves(say)
        .addMoves(NORTH)
        .addActors(ASH)
        .addActors(BRYN)
        .addActors(actor)
        .build();
  }

  private static MovePlanner parallel(
      BiFunction<ReadItemFactsRequest, Deadline, Iterator<ReadItemFactsResponse>> items) {
    var routes = new CompletableFuture<ReadMoveRoutesResponse>();
    var limits = new ArrayList<Deadline>();
    var reads =
        new PlanningReads(
            (query, limit) -> {
              assertThat(query.getMovesList()).containsExactly(NORTH);
              limits.add(limit);
              return routes;
            },
            (query, limit) -> {
              assertThat(limits).hasSize(1);
              assertThat(limit.isBefore(limits.getFirst())).isTrue();
              assertThat(query.getMovesList()).containsExactly(GET_LAMP);
              assertThat(query.getTurn()).isEqualTo(TURN);
              assertThat(
                      routes.complete(
                          ReadMoveRoutesResponse.newBuilder()
                              .setTurn(TURN)
                              .addAnswers(
                                  MoveRouteAnswer.newBuilder()
                                      .setMove(NORTH)
                                      .setRoute(ROUTE.getRoute()))
                              .build()))
                  .isTrue();
              return items.apply(query, limit);
            },
            (query, limit) -> {
              throw new AssertionError();
            });
    return new MovePlanner(reads, region -> 1000);
  }

  @Test
  void examinationSharesTheBoundedItemReadAndKeepsItsOrderedMutation() {
    var examine =
        NORTH.toBuilder()
            .clearDirection()
            .setPlace(GET_LAMP.getPlace())
            .setAction(PlayerAction.newBuilder().setKind(Kind.KIND_EXAMINE).setItem("lamp"))
            .build();
    var request =
        PlanMovesRequest.newBuilder()
            .setTurn(TURN)
            .addMoves(examine)
            .addMoves(GET_LAMP)
            .addActors(ASH)
            .addActors(BRYN)
            .build();
    var planner =
        new MovePlanner(
            new PlanningReads(
                (query, limit) -> {
                  throw new AssertionError("no route read");
                },
                (query, limit) -> {
                  assertThat(query.getMovesList()).containsExactly(examine, GET_LAMP);
                  assertThat(query.getTurn()).isEqualTo(TURN);
                  return List.of(
                          ReadItemFactsResponse.newBuilder()
                              .setTurn(TURN)
                              .addFacts(ItemFacts.newBuilder().setCommandId(examine.getCommandId()))
                              .build(),
                          ReadItemFactsResponse.newBuilder()
                              .setTurn(TURN)
                              .addFacts(
                                  ItemFacts.newBuilder()
                                      .setCommandId(GET_LAMP.getCommandId())
                                      .addItems(LAMP))
                              .build())
                      .iterator();
                },
                (query, limit) -> {
                  throw new AssertionError("no carried read");
                }),
            region -> {
              throw new AssertionError("no walking delay");
            });
    var plans = planner.plan(request).getPlansList();
    assertThat(plans).hasSize(2);
    assertThat(plans.getFirst().getMove()).isEqualTo(examine);
    assertThat(plans.getFirst().getItem().hasExaminePlayer()).isTrue();
    assertThat(plans.getFirst().getItem().getExaminePlayer()).isEmpty();
    assertThat(plans.getFirst().getPresentation().getText()).isEmpty();
    assertThat(plans.getLast().getItem()).isEqualTo(PICKUP.getItem());
  }

  @Test
  void oneReadPerParticipantStartsBeforeEitherWaitAndResultsStayInOrder() {
    var planner =
        parallel((query, limit) ->
            List.of(
                    ReadItemFactsResponse.newBuilder()
                        .setTurn(TURN)
                        .addFacts(
                            ItemFacts.newBuilder()
                                .setCommandId(GET_LAMP.getCommandId())
                                .addItems(LAMP))
                        .build())
                .iterator());
    var plans = planner.plan(mixed()).getPlansList();
    assertThat(plans).hasSize(3);
    assertThat(plans.getFirst().getItem()).isEqualTo(PICKUP.getItem());
    assertThat(plans.getFirst().getPresentation().getActor()).isEqualTo("Bryn");
    assertThat(plans.getFirst().hasStepDelayMs()).isFalse();
    assertThat(plans.get(1).getSpeech().getListenersList())
        .containsExactly(ASH.getCharacterId(), BRYN.getCharacterId());
    assertThat(plans.getLast()).isEqualTo(ROUTE);
  }

  @Test
  void twoHundredGetsInOneFullRoomAndAStepFitOneCappedRead() throws Exception {
    int cap = 4 * 1024 * 1024;
    var picked = PlanMovesRequest.newBuilder().setTurn(TURN);
    var ground = new ArrayList<ItemFact>();
    var kind = LAMP.getKind().toBuilder().setGameVersionId(UUID.randomUUID().toString()).build();
    for (int i = 0; i < 200; i++) {
      String id = "019d22d0-8000-789a-8152-" + (100000000000L + i);
      ground.add(LAMP.toBuilder().setKind(kind).setItemId(id).build());
      picked.addMoves(
          GET_LAMP.toBuilder()
              .setCommandId("019d22d0-9000-789a-8152-" + (100000000000L + i))
              .setPlayer(
                  GET_LAMP.getPlayer().toBuilder().setCharacterId(UUID.randomUUID().toString())));
    }
    picked.addMoves(NORTH);
    var frames = new ArrayList<ReadItemFactsResponse>();
    for (int i = 0; i < 200; i++) {
      frames.add(
          ReadItemFactsResponse.newBuilder()
              .setTurn(TURN)
              .addFacts(
                  ItemFacts.newBuilder()
                      .setCommandId(picked.getMoves(i).getCommandId())
                      .addAllItems(ground))
              .build());
    }
    assertThat(frames.stream().mapToInt(ReadItemFactsResponse::getSerializedSize).sum())
        .isGreaterThan(cap);
    var service =
        new RegionItemsServiceGrpc.RegionItemsServiceImplBase() {
          @Override
          public void readItemFacts(
              ReadItemFactsRequest query, StreamObserver<ReadItemFactsResponse> replies) {
            frames.forEach(replies::onNext);
            replies.onCompleted();
          }
        };
    var server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .addService(service)
            .build()
            .start();
    try {
      var channel =
          NettyChannelBuilder.forAddress("127.0.0.1", server.getPort())
              .usePlaintext()
              .maxInboundMessageSize(cap)
              .build();
      try {
        var stub = RegionItemsServiceGrpc.newBlockingStub(channel);
        var routes =
            ReadMoveRoutesResponse.newBuilder()
                .setTurn(TURN)
                .addAnswers(MoveRouteAnswer.newBuilder().setMove(NORTH).setRoute(ROUTE.getRoute()))
                .build();
        var reads =
            new PlanningReads(
                (query, limit) -> completedFuture(routes),
                (query, limit) -> {
                  assertThat(query.getMovesCount()).isEqualTo(200);
                  return stub.withDeadline(limit).readItemFacts(query);
                },
                (query, limit) -> {
                  throw new AssertionError();
                });
        var plans = new MovePlanner(reads, region -> 1000).plan(picked.build()).getPlansList();
        assertThat(plans).hasSize(201);
        assertThat(plans.subList(0, 200))
            .allMatch(plan -> plan.getItem().getItemId().equals(ground.getFirst().getItemId()));
        assertThat(plans.getLast()).isEqualTo(ROUTE);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void oneActorsUnreadableItemsRefuseOnlyTheirOwnCommand() {
    var facts =
        ItemFacts.newBuilder().setCommandId(GET_LAMP.getCommandId()).setUnreadable(true).build();
    var planner =
        parallel((query, limit) ->
            List.of(ReadItemFactsResponse.newBuilder().setTurn(TURN).addFacts(facts).build())
                .iterator());
    var plans = planner.plan(mixed()).getPlansList();
    // Unlike ITEM_UNAVAILABLE, this doesn't hold back everyone else's items.
    assertThat(plans.getFirst().getRefusalReason()).isEqualTo("ITEMS_UNREADABLE");
    assertThat(plans.get(1).hasSpeech()).isTrue();
    assertThat(plans.getLast()).isEqualTo(ROUTE);

    var other =
        GET_LAMP.toBuilder()
            .setCommandId("019d22d0-8000-789a-8152-bb3a0aa51645")
            .setPlayer(
                GET_LAMP.getPlayer().toBuilder().setCharacterId(ASH.getCharacterId()).build())
            .build();
    var readable =
        ItemFacts.newBuilder()
            .setCommandId(other.getCommandId())
            .addItems(ItemPlannerTest.LAMP)
            .build();
    var reads =
        new PlanningReads(
            (query, limit) -> {
              throw new AssertionError();
            },
            (query, limit) ->
                List.of(facts, readable).stream()
                    .map(answer ->
                        ReadItemFactsResponse.newBuilder().setTurn(TURN).addFacts(answer).build())
                    .iterator(),
            (query, limit) -> {
              throw new AssertionError();
            });
    var both =
        new MovePlanner(reads, region -> 1000)
            .plan(
                PlanMovesRequest.newBuilder()
                    .setTurn(TURN)
                    .addMoves(GET_LAMP)
                    .addMoves(other)
                    .addActors(ASH)
                    .addActors(BRYN)
                    .build())
            .getPlansList();
    assertThat(both.getFirst().getRefusalReason()).isEqualTo("ITEMS_UNREADABLE");
    assertThat(both.getLast().getItem()).isEqualTo(PICKUP.getItem());
  }

  @Test
  void unavailableItemReadDefersOnlyTheItemAndMismatchedFactsFailThePlan() {
    for (var status :
        List.of(Status.UNAVAILABLE, Status.DEADLINE_EXCEEDED, Status.RESOURCE_EXHAUSTED)) {
      var planner =
          parallel((query, limit) -> {
            throw status.asRuntimeException();
          });
      var plans = planner.plan(mixed()).getPlansList();
      assertThat(plans.getFirst().getRefusalReason()).isEqualTo("ITEM_UNAVAILABLE");
      assertThat(plans.getFirst().getPresentation().getKind()).isEqualTo("GET");
      assertThat(plans.get(1).hasSpeech()).isTrue();
      assertThat(plans.getLast()).isEqualTo(ROUTE);
    }
    var planner =
        parallel((query, limit) ->
            List.of(
                    ReadItemFactsResponse.newBuilder()
                        .setTurn(TURN)
                        .addFacts(ItemFacts.newBuilder().setCommandId(NORTH.getCommandId()))
                        .build())
                .iterator());
    assertThatThrownBy(() -> planner.plan(mixed()))
        .isInstanceOf(StatusRuntimeException.class)
        .hasMessageContaining("DATA_LOSS");
  }

  @Test
  void internalAwardsCannotBePickedAsPlayerActions() {
    var request =
        PlanMovesRequest.newBuilder()
            .setTurn(TURN)
            .addMoves(
                GET_LAMP.toBuilder().setAction(PlayerAction.newBuilder().setKind(Kind.KIND_CREATE)))
            .build();
    var planner =
        new MovePlanner(
            query -> {
              throw new AssertionError();
            },
            region -> 0);
    assertThatThrownBy(() -> planner.plan(request)).hasMessageContaining("INVALID_ARGUMENT");
  }

  @Test
  void inventoryRequiresTheOriginalReadProofAndOnlyCarriedItems() {
    var read =
        LookRead.newBuilder()
            .setPlayer(LOOK.getPlayer())
            .setFloor(LOOK.getFloor())
            .setWork(LOOK.getEntity())
            .build();
    var request = ResolveInventoryRequest.newBuilder().setRead(read).build();
    var result =
        ReadCarriedResponse.newBuilder()
            .setProof(RegionLookEvidence.proof(read, 3, "items"))
            .addItems(LAMP.toBuilder().setHolder(ItemFact.Holder.HOLDER_CARRIED));
    var reads =
        new PlanningReads(
            (query, limit) -> {
              throw new AssertionError();
            },
            (query, limit) -> {
              throw new AssertionError();
            },
            (query, limit) -> {
              assertThat(query.getRead()).isEqualTo(read);
              return completedFuture(result.build());
            });
    var planner = new MovePlanner(reads, region -> 1000);
    assertThat(planner.inventory(request).getItemsList()).isEqualTo(result.getItemsList());
    result.addItems(LAMP);
    assertThatThrownBy(() -> planner.inventory(request))
        .hasMessageContaining("FAILED_PRECONDITION");
    result.clearItems().clearProof();
    assertThatThrownBy(() -> planner.inventory(request))
        .hasMessageContaining("FAILED_PRECONDITION");
    result.setProof(RegionLookEvidence.proof(read, 3, "items"));
    assertThat(planner.inventory(request).getItemsList()).isEmpty();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> planner.inventory(request))
          .hasMessageContaining("FAILED_PRECONDITION");
      assertThatThrownBy(() -> planner.plan(mixed())).hasMessageContaining("FAILED_PRECONDITION");
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }
}
