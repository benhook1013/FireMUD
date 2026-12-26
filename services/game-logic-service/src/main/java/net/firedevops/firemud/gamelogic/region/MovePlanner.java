package net.firedevops.firemud.gamelogic.region;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.firedevops.firemud.gamelogic.region.PlanningReads.await;

import io.grpc.Channel;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFacts;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Resolve every action against pre-tick state. At most one concurrent read per participant. */
public final class MovePlanner {
  private final PlanningReads reads;
  private final long timeoutMs;
  private final ToLongFunction<CommandRegion> stepDelayMs;

  public MovePlanner(
      Channel world,
      Channel entity,
      String namespace,
      long timeoutMs,
      ToLongFunction<CommandRegion> stepDelayMs) {
    this(PlanningReads.connect(world, entity, namespace), timeoutMs, stepDelayMs);
  }

  MovePlanner(
      Function<ReadMoveRoutesRequest, ReadMoveRoutesResponse> routes,
      ToLongFunction<CommandRegion> stepDelayMs) {
    this(
        new PlanningReads(
            (query, limit) -> completedFuture(routes.apply(query)),
            (query, limit) -> {
              throw new UnsupportedOperationException();
            },
            (query, limit) -> {
              throw new UnsupportedOperationException();
            }),
        2000,
        stepDelayMs);
  }

  MovePlanner(PlanningReads reads, long timeoutMs, ToLongFunction<CommandRegion> stepDelayMs) {
    if (timeoutMs <= 0) throw new IllegalArgumentException("Read deadline required");
    this.reads = Objects.requireNonNull(reads);
    this.timeoutMs = timeoutMs;
    this.stepDelayMs = Objects.requireNonNull(stepDelayMs);
  }

  // Game Session owns the end-to-end deadline, including the longer repeated PLAN.
  static Deadline readDeadline(Deadline caller, long fallbackMs) {
    return caller == null
        ? Deadline.after(fallbackMs, TimeUnit.MILLISECONDS)
        : caller.minimum(Deadline.after(2, TimeUnit.SECONDS));
  }

  private static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
  }

  public ResolveInventoryResponse inventory(ResolveInventoryRequest request) {
    var read = request.getRead();
    if (!request.getUnknownFields().asMap().isEmpty())
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    RegionLookEvidence.requireRead(read);
    requireNoTransaction();
    var deadline = readDeadline(Context.current().getDeadline(), 2000);
    var carried =
        await(
            reads.carried().apply(ReadCarriedRequest.newBuilder().setRead(read).build(), deadline),
            deadline);
    RegionLookEvidence.requireProof(read, carried.getProof());
    if (!carried.getUnknownFields().asMap().isEmpty()
        || carried.getItemsList().stream()
            .anyMatch(item -> item.getHolder() != ItemFact.Holder.CARRIED))
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    ItemPlanner.checkFacts(carried.getItemsList());
    return ResolveInventoryResponse.newBuilder()
        .setProof(carried.getProof())
        .addAllItems(carried.getItemsList())
        .build();
  }

  public PlanMovesResponse plan(PlanMovesRequest picked) {
    if (!MovePlanChecks.valid(picked)) throw Status.INVALID_ARGUMENT.asRuntimeException();
    requireNoTransaction();
    var turn = picked.getTurn();
    var routes = ReadMoveRoutesRequest.newBuilder().setTurn(turn);
    var items = ReadItemFactsRequest.newBuilder().setTurn(turn);
    for (var move : picked.getMovesList()) {
      if (!move.hasAction()) routes.addMoves(move);
      else
        switch (move.getAction().getKind()) {
          case CREATE -> throw Status.INVALID_ARGUMENT.asRuntimeException();
          case SAY, WHISPER, TELL -> {}
          default -> items.addMoves(move);
        }
    }
    long delay =
        routes.getMovesCount() == 0 ? 0 : stepDelayMs.applyAsLong(turn.getOwner().getRegion());
    if (delay < 0) throw Status.FAILED_PRECONDITION.asRuntimeException();
    var deadline = readDeadline(Context.current().getDeadline(), timeoutMs);
    var world = routes.getMovesCount() == 0 ? null : reads.routes().apply(routes.build(), deadline);
    try {
      // Reserve time to return the other plans if Entity is silent.
      var itemLimit =
          deadline.offset(
              -Math.max(0, deadline.timeRemaining(TimeUnit.NANOSECONDS) / 4), TimeUnit.NANOSECONDS);
      var facts = itemFacts(items.build(), itemLimit);
      var steps =
          world == null
              ? List.<MoveRouteAnswer>of()
              : routeAnswers(routes.build(), await(world, deadline));
      return combine(picked, steps, facts, delay);
    } finally {
      if (world != null && !world.isDone()) world.cancel(true);
    }
  }

  private List<ItemFacts> itemFacts(ReadItemFactsRequest request, Deadline limit) {
    if (request.getMovesCount() == 0) return List.of();
    ReadItemFactsResponse response;
    try {
      response = await(reads.items().apply(request, limit), limit);
    } catch (StatusRuntimeException failure) {
      var code = failure.getStatus().getCode();
      if (code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED)
        return List.of();
      throw failure;
    }
    if (!request.getTurn().equals(response.getTurn())
        || request.getMovesCount() != response.getFactsCount()
        || !response.getUnknownFields().asMap().isEmpty())
      throw Status.DATA_LOSS.asRuntimeException();
    for (int i = 0; i < request.getMovesCount(); i++) {
      var facts = response.getFacts(i);
      if (!facts.getUnknownFields().asMap().isEmpty()
          || !facts.getCommandId().equals(request.getMoves(i).getCommandId()))
        throw Status.DATA_LOSS.asRuntimeException();
      if (facts.getUnreadable() && facts.getItemsCount() > 0)
        throw Status.DATA_LOSS.asRuntimeException();
      ItemPlanner.checkFacts(facts.getItemsList());
    }
    return response.getFactsList();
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
      PlanMovesRequest picked, List<MoveRouteAnswer> routes, List<ItemFacts> items, long delay) {
    var result = PlanMovesResponse.newBuilder().setTurn(picked.getTurn());
    var steps = routes.iterator();
    var facts = items.iterator();
    var planner = new ItemPlanner();
    for (var move : picked.getMovesList()) {
      var plan = result.addPlansBuilder().setMove(move).setCost(1);
      if (!move.hasAction()) {
        var route = steps.next();
        if (route.hasRoute()) plan.setRoute(route.getRoute()).setStepDelayMs(delay);
        else plan.setRefusalReason(route.getRefusalReason()).setStepDelayMs(0);
        continue;
      }
      var kind = move.getAction().getKind();
      plan.getPresentationBuilder().setKind(kind.name());
      SpeechPlanner.describeActor(plan, picked.getActorsList());
      switch (kind) {
        case SAY, WHISPER, TELL -> SpeechPlanner.plan(plan, picked.getActorsList());
        default -> {
          var known = facts.hasNext() ? facts.next() : null;
          // Without any answer the region asks again. One unreadable actor holds up nobody else.
          if (known == null) plan.setRefusalReason("ITEM_UNAVAILABLE");
          else if (known.getUnreadable()) plan.setRefusalReason("ITEMS_UNREADABLE");
          else planner.plan(plan, known.getItemsList());
        }
      }
    }
    var planned = result.build();
    if (!MovePlanChecks.matches(picked, planned)) throw Status.DATA_LOSS.asRuntimeException();
    return planned;
  }
}
