package net.firedevops.firemud.gamelogic.region;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ActorPlace;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MovePlannerTest {
  @Test
  void unavailableCodecPreparationDoesNotGateTheFirstRequest() {
    var attempts = new AtomicInteger();
    MovePlanChecks.prepareCodecs(() -> {
      attempts.incrementAndGet();
      throw new IllegalStateException("unavailable");
    });
    MovePlanChecks.prepareCodecs(attempts::incrementAndGet);
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(MovePlanChecks.valid(pick(1))).isTrue();
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private static PlanMovesRequest pick(int count) {
    var region =
        CommandRegion.newBuilder()
            .setTenantId(id())
            .setGameInstanceId(id())
            .setRegionId(id())
            .build();
    var owner =
        RegionOwner.newBuilder()
            .setRegion(region)
            .setRegionEpoch(1)
            .setOwnerCount(1)
            .setExecutorFence("opaque");
    var pick =
        PlanMovesRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(0));
    for (int i = 0; i < count; i++) {
      pick.addMoves(
          PickedMove.newBuilder()
              .setPlayer(
                  PlayerExecutionContext.newBuilder()
                      .setTenantId(region.getTenantId())
                      .setGameInstanceId(region.getGameInstanceId())
                      .setAccountId(id())
                      .setSessionId(id())
                      .setCharacterId(id())
                      .setPlayableStateNamespaceId(id())
                      .setPlayableStateScope("SHARED"))
              .setCommandId("019d22d0-7000-7123-b212-%012d".formatted(i))
              .setContentFingerprint(ByteString.copyFrom(new byte[32]))
              .setBindingGeneration("1")
              .setActorOrder(1)
              .setCommandRevision(1)
              .setDirection("NORTH"));
    }
    return pick.build();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 50})
  void oneWorldReadPreservesOrderRefusalsVersionsAndConfiguredPace(int count) {
    var request = pick(count);
    var reads = new AtomicInteger();
    var route =
        MoveRoute.newBuilder()
            .setExitId(11)
            .setFromRoomInstanceId(4)
            .setFromLocationVersion(0)
            .setToRoomInstanceId(5)
            .setLifecycleEpoch(7)
            .build();
    var planner =
        new MovePlanner(
            query -> {
              reads.incrementAndGet();
              assertThat(query.getTurn()).isEqualTo(request.getTurn());
              assertThat(query.getMovesList()).isEqualTo(request.getMovesList());
              var facts = ReadMoveRoutesResponse.newBuilder().setTurn(query.getTurn());
              for (int i = 0; i < count; i++) {
                var answer = MoveRouteAnswer.newBuilder().setMove(query.getMoves(i));
                facts.addAnswers(
                    i % 2 == 0 ? answer.setRoute(route) : answer.setRefusalReason("WALL"));
              }
              return facts.build();
            },
            region -> 1250);
    assertThat(reads.get()).isZero();
    var planned = planner.plan(request);
    assertThat(reads.get()).isOne();
    assertThat(planned.getPlansCount()).isEqualTo(count);
    for (int i = 0; i < count; i++) {
      var plan = planned.getPlans(i);
      assertThat(plan.getCost()).isOne();
      assertThat(plan.getMove()).isEqualTo(request.getMoves(i));
      if (i % 2 == 0) {
        assertThat(plan.getRoute()).isEqualTo(route);
        assertThat(plan.getStepDelayMs()).isEqualTo(1250);
      } else {
        assertThat(plan.getRefusalReason()).isEqualTo("WALL");
        assertThat(plan.getStepDelayMs()).isZero();
      }
    }
  }

  @Test
  void mixedReadFiltersSpeechAndRecombinesPlansInOriginalOrder() {
    var picks = pick(4);
    var place =
        ActorPlace.newBuilder().setRoomInstanceId(4).setLocationVersion(0).setLifecycleEpoch(7);
    var say = PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_SAY).setText("hello");
    var firstSpeech =
        picks.getMoves(0).toBuilder().clearDirection().setPlace(place).setAction(say).build();
    var moved = picks.getMoves(1);
    var secondSpeech =
        picks.getMoves(2).toBuilder().clearDirection().setPlace(place).setAction(say).build();
    var refused = picks.getMoves(3);
    var actors =
        List.of(
            ConnectedActor.newBuilder()
                .setCharacterId(firstSpeech.getPlayer().getCharacterId())
                .setRoomInstanceId(4)
                .setName("Ash")
                .build(),
            ConnectedActor.newBuilder()
                .setCharacterId(secondSpeech.getPlayer().getCharacterId())
                .setRoomInstanceId(4)
                .setName("Bryn")
                .build());
    var request =
        picks.toBuilder()
            .setMoves(0, firstSpeech)
            .setMoves(2, secondSpeech)
            .addAllActors(actors)
            .build();
    var route =
        MoveRoute.newBuilder()
            .setExitId(11)
            .setFromRoomInstanceId(4)
            .setFromLocationVersion(0)
            .setToRoomInstanceId(5)
            .setLifecycleEpoch(7)
            .build();
    var reads = new AtomicInteger();
    var planner =
        new MovePlanner(
            query -> {
              reads.incrementAndGet();
              assertThat(query.getTurn()).isEqualTo(request.getTurn());
              assertThat(query.getMovesList()).containsExactly(moved, refused);
              return ReadMoveRoutesResponse.newBuilder()
                  .setTurn(query.getTurn())
                  .addAnswers(MoveRouteAnswer.newBuilder().setMove(moved).setRoute(route))
                  .addAnswers(
                      MoveRouteAnswer.newBuilder().setMove(refused).setRefusalReason("WALL"))
                  .build();
            },
            region -> 1250);

    var planned = planner.plan(request);
    assertThat(reads.get()).isOne();
    assertThat(planned.getTurn()).isEqualTo(request.getTurn());
    assertThat(planned.getPlansCount()).isEqualTo(4);
    for (int i = 0; i < request.getMovesCount(); i++) {
      assertThat(planned.getPlans(i).getMove()).isEqualTo(request.getMoves(i));
      assertThat(planned.getPlans(i).getCost()).isOne();
    }
    assertThat(planned.getPlans(0).hasStepDelayMs()).isFalse();
    assertThat(planned.getPlans(0).getSpeech().getListenersList())
        .containsExactly(secondSpeech.getPlayer().getCharacterId());
    assertThat(planned.getPlans(1).getRoute()).isEqualTo(route);
    assertThat(planned.getPlans(1).getStepDelayMs()).isEqualTo(1250);
    assertThat(planned.getPlans(2).hasStepDelayMs()).isFalse();
    assertThat(planned.getPlans(2).getSpeech().getListenersList())
        .containsExactly(firstSpeech.getPlayer().getCharacterId());
    assertThat(planned.getPlans(3).getRefusalReason()).isEqualTo("WALL");
    assertThat(planned.getPlans(3).getStepDelayMs()).isZero();
  }

  @Test
  void rejectsRepeatedActorsBeforeReadAndSwappedOrMissingFactsBeforeSeal() {
    var request = pick(2);
    var reads = new AtomicInteger();
    var planner =
        new MovePlanner(
            query -> {
              reads.incrementAndGet();
              var result = ReadMoveRoutesResponse.newBuilder().setTurn(query.getTurn());
              for (var move : query.getMovesList().reversed()) {
                if (query.getMovesCount() > 1)
                  result.addAnswers(
                      MoveRouteAnswer.newBuilder().setMove(move).setRefusalReason("WALL"));
              }
              return result.build();
            },
            region -> 1000);
    var duplicate = request.toBuilder().setMoves(1, request.getMoves(0)).build();
    assertThatThrownBy(() -> planner.plan(duplicate)).isInstanceOf(StatusRuntimeException.class);
    assertThat(reads.get()).isZero();
    assertThatThrownBy(() -> planner.plan(request)).isInstanceOf(StatusRuntimeException.class);
    assertThatThrownBy(() -> planner.plan(pick(1))).isInstanceOf(StatusRuntimeException.class);
  }

  @Test
  void worldReadInheritsTheCallersDeadlineUpToTwoSeconds() {
    var short80 = Deadline.after(80, TimeUnit.MILLISECONDS);
    assertThat(MovePlanner.readDeadline(short80)).isEqualTo(short80);
    for (var caller : new Deadline[] {null, Deadline.after(1, TimeUnit.MINUTES)})
      assertThat(MovePlanner.readDeadline(caller).timeRemaining(TimeUnit.MILLISECONDS))
          .isBetween(1000L, 2000L);
  }

  @Test
  void onlyGameSessionOnThisExactPrivateMethodCanPlan() {
    var planner =
        new MovePlanner(
            query ->
                ReadMoveRoutesResponse.newBuilder()
                    .setTurn(query.getTurn())
                    .addAnswers(
                        MoveRouteAnswer.newBuilder()
                            .setMove(query.getMoves(0))
                            .setRefusalReason("WALL"))
                    .build(),
            region -> 1000);
    var rpc =
        new RegionPlanningRpc(
            "playable-dev",
            method -> {
              assertThat(method)
                  .isEqualTo(RegionPlanningServiceGrpc.getPlanMovesMethod().getFullMethodName());
              return GrpcPeerIdentity.current();
            },
            planner,
            ignored -> {
              throw new AssertionError();
            });
    var result = new java.util.ArrayList<Status.Code>();
    StreamObserver<PlanMovesResponse> observer =
        new StreamObserver<>() {
          public void onNext(PlanMovesResponse response) {
            assertThat(response.getPlansCount()).isOne();
          }

          public void onCompleted() {
            result.add(Status.Code.OK);
          }

          public void onError(Throwable error) {
            result.add(Status.fromThrowable(error).getCode());
          }
        };
    rpc.planMoves(pick(1), observer);
    for (String service : new String[] {"world-management-service", "game-session-service"}) {
      var peer =
          new GrpcPeerIdentity(
              "spiffe://firemud/ns/playable-dev/sa/" + service, "playable-dev", service);
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
          .run(() -> rpc.planMoves(pick(1), observer));
    }
    assertThat(result)
        .containsExactly(
            Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED, Status.Code.OK);
  }
}
