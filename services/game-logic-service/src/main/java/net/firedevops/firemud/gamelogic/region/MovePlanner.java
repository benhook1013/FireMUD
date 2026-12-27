package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Plan speech from connected players and fetch routes only for steps, in one World call. */
public final class MovePlanner {
  private final Function<ReadMoveRoutesRequest, ReadMoveRoutesResponse> routes;
  private final ToLongFunction<CommandRegion> stepDelayMs;

  public MovePlanner(
      io.grpc.Channel world, String namespace, ToLongFunction<CommandRegion> stepDelayMs) {
    RegionMovesServiceGrpc.getReadMoveRoutesMethod();
    if (world instanceof io.grpc.ManagedChannel channel) channel.getState(true);
    var peer = "spiffe://firemud/ns/" + namespace + "/sa/world-management-service";
    var client =
        RegionMovesServiceGrpc.newBlockingStub(world)
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
    this(
        request ->
            client
                .withDeadline(readDeadline(Context.current().getDeadline()))
                .readMoveRoutes(request),
        stepDelayMs);
  }

  // Game Session owns the end-to-end deadline. This is the same limit when a caller sends none.
  static Deadline readDeadline(Deadline caller) {
    var limit = Deadline.after(2, TimeUnit.SECONDS);
    return caller == null ? limit : caller.minimum(limit);
  }

  MovePlanner(
      Function<ReadMoveRoutesRequest, ReadMoveRoutesResponse> routes,
      ToLongFunction<CommandRegion> stepDelayMs) {
    this.routes = Objects.requireNonNull(routes);
    this.stepDelayMs = Objects.requireNonNull(stepDelayMs);
    MovePlanChecks.prepareCodecs();
  }

  private static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
  }

  public PlanMovesResponse plan(PlanMovesRequest picked) {
    if (!MovePlanChecks.valid(picked)) throw Status.INVALID_ARGUMENT.asRuntimeException();
    requireNoTransaction();
    var turn = picked.getTurn();

    var query = ReadMoveRoutesRequest.newBuilder().setTurn(turn);
    for (var move : picked.getMovesList()) if (!move.hasAction()) query.addMoves(move);
    long delay =
        query.getMovesCount() == 0 ? 0 : stepDelayMs.applyAsLong(turn.getOwner().getRegion());
    if (delay < 0) throw Status.FAILED_PRECONDITION.asRuntimeException();
    var request = query.build();
    var steps =
        request.getMovesCount() == 0
            ? List.<MoveRouteAnswer>of()
            : routeAnswers(request, routes.apply(request));
    return combine(picked, steps, delay);
  }

  private static List<MoveRouteAnswer> routeAnswers(
      ReadMoveRoutesRequest request, ReadMoveRoutesResponse response) {
    if (!request.getTurn().equals(response.getTurn())
        || request.getMovesCount() != response.getAnswersCount()
        || !response.getUnknownFields().asMap().isEmpty())
      throw Status.DATA_LOSS.asRuntimeException();
    for (int i = 0; i < request.getMovesCount(); i++) {
      var answer = response.getAnswers(i);
      if (!answer.getUnknownFields().asMap().isEmpty()
          || !answer.getMove().equals(request.getMoves(i)))
        throw Status.DATA_LOSS.asRuntimeException();
    }
    return response.getAnswersList();
  }

  private static PlanMovesResponse combine(
      PlanMovesRequest picked, List<MoveRouteAnswer> routes, long delay) {
    var result = PlanMovesResponse.newBuilder().setTurn(picked.getTurn());
    var steps = routes.iterator();
    for (var move : picked.getMovesList()) {
      var plan = result.addPlansBuilder().setMove(move).setCost(1);
      if (!move.hasAction()) {
        var route = steps.next();
        if (route.hasRoute()) plan.setRoute(route.getRoute()).setStepDelayMs(delay);
        else plan.setRefusalReason(route.getRefusalReason()).setStepDelayMs(0);
        continue;
      }
      var kind = move.getAction().getKind();
      plan.getPresentationBuilder().setKind(commandName(kind));
      SpeechPlanner.describeActor(plan, picked.getActorsList());
      SpeechPlanner.plan(plan, picked.getActorsList());
    }
    var planned = result.build();
    if (!MovePlanChecks.matches(picked, planned)) throw Status.DATA_LOSS.asRuntimeException();
    return planned;
  }
}
