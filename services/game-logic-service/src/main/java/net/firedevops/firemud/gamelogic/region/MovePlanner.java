package net.firedevops.firemud.gamelogic.region;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Resolve independent steps against one pre-tick snapshot. No per-actor reads or writes. */
public final class MovePlanner {
  private final Function<ReadMoveRoutesRequest, ReadMoveRoutesResponse> routes;
  private final ToLongFunction<CommandRegion> stepDelayMs;

  public MovePlanner(
      io.grpc.Channel world,
      String namespace,
      long timeoutMs,
      ToLongFunction<CommandRegion> stepDelayMs) {
    if (timeoutMs <= 0) throw new IllegalArgumentException("Route deadline required");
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
                .withDeadline(readDeadline(Context.current().getDeadline(), timeoutMs))
                .readMoveRoutes(request),
        stepDelayMs);
  }

  // Game Session owns the end-to-end deadline, including the longer repeated PLAN.
  static Deadline readDeadline(Deadline caller, long fallbackMs) {
    return caller == null
        ? Deadline.after(fallbackMs, TimeUnit.MILLISECONDS)
        : caller.minimum(Deadline.after(2, TimeUnit.SECONDS));
  }

  MovePlanner(
      Function<ReadMoveRoutesRequest, ReadMoveRoutesResponse> routes,
      ToLongFunction<CommandRegion> stepDelayMs) {
    this.routes = Objects.requireNonNull(routes);
    this.stepDelayMs = Objects.requireNonNull(stepDelayMs);
    MovePlanChecks.prepareCodecs();
  }

  public PlanMovesResponse plan(PlanMovesRequest picked) {
    if (!MovePlanChecks.valid(picked)) throw Status.INVALID_ARGUMENT.asRuntimeException();
    var turn = picked.getTurn();
    long delay = stepDelayMs.applyAsLong(turn.getOwner().getRegion());
    if (delay < 0
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    var facts =
        routes.apply(
            ReadMoveRoutesRequest.newBuilder()
                .setTurn(turn)
                .addAllMoves(picked.getMovesList())
                .build());
    if (!turn.equals(facts.getTurn())
        || facts.getAnswersCount() != picked.getMovesCount()
        || !facts.getUnknownFields().asMap().isEmpty()) {
      throw Status.DATA_LOSS.asRuntimeException();
    }
    var result = PlanMovesResponse.newBuilder().setTurn(turn);
    for (var answer : facts.getAnswersList()) {
      if (!answer.getUnknownFields().asMap().isEmpty()) throw Status.DATA_LOSS.asRuntimeException();
      var plan = MovePlan.newBuilder().setMove(answer.getMove()).setCost(1);
      if (answer.hasRoute()) {
        plan.setRoute(answer.getRoute()).setStepDelayMs(delay);
      } else {
        plan.setRefusalReason(answer.getRefusalReason()).setStepDelayMs(0);
      }
      result.addPlans(plan);
    }
    var planned = result.build();
    if (!MovePlanChecks.matches(picked, planned)) throw Status.DATA_LOSS.asRuntimeException();
    return planned;
  }
}
