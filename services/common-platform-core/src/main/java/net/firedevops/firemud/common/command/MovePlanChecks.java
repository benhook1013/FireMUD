package net.firedevops.firemud.common.command;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import java.util.HashSet;
import java.util.List;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;

/** Validate both sides of planning before a route read or a seal transaction. */
public final class MovePlanChecks {
  private MovePlanChecks() {}

  /** Link nested builders and parsers before the first plan. Nothing leaves this process. */
  public static void prepareCodecs(Runnable... localSerializers) {
    try {
      List<MessageLite> messages =
          List.of(
              PlanMovesRequest.getDefaultInstance(),
              PlanMovesResponse.getDefaultInstance(),
              PickedMove.getDefaultInstance(),
              MovePlan.getDefaultInstance(),
              ReadMoveRoutesRequest.getDefaultInstance(),
              ReadMoveRoutesResponse.getDefaultInstance(),
              MoveRouteAnswer.getDefaultInstance(),
              MoveRoute.getDefaultInstance(),
              ApplyMoveBatchRequest.getDefaultInstance(),
              ApplyMoveBatchResponse.getDefaultInstance(),
              MoveBatch.getDefaultInstance(),
              SealedMove.getDefaultInstance(),
              MoveBatchAnswers.getDefaultInstance(),
              MoveAnswer.getDefaultInstance());
      for (var empty : messages) {
        empty.getParserForType().parseFrom(empty.toByteArray());
      }
      for (var prepare : localSerializers) prepare.run();
    } catch (InvalidProtocolBufferException | RuntimeException unavailable) {
      // Preparation is optional. The first real call still validates and uses the ordinary codecs.
      System.getLogger(MovePlanChecks.class.getName())
          .log(System.Logger.Level.WARNING, "Could not prepare regional move codecs");
    }
  }

  public static boolean valid(PlanMovesRequest request) {
    var turn = request.getTurn();
    if (!request.getUnknownFields().asMap().isEmpty()
        || !turn.getUnknownFields().asMap().isEmpty()
        || !turn.hasTickId()
        || turn.getTickId() < 0
        || !MoveBatchContract.validOwner(turn.getOwner())
        || request.getMovesCount() == 0) {
      return false;
    }
    var commands = new HashSet<String>();
    var actors = new HashSet<String>();
    for (var move : request.getMovesList()) {
      if (!MoveBatchContract.validPick(turn.getOwner(), move)
          || !commands.add(move.getCommandId())
          || !actors.add(move.getPlayer().getCharacterId())) {
        return false;
      }
    }
    return true;
  }

  public static boolean matches(PlanMovesRequest picked, PlanMovesResponse plans) {
    if (!plans.getUnknownFields().asMap().isEmpty()
        || !picked.getTurn().equals(plans.getTurn())
        || plans.getPlansCount() != picked.getMovesCount()) {
      return false;
    }
    for (int i = 0; i < plans.getPlansCount(); i++) {
      var plan = plans.getPlans(i);
      if (!plan.getUnknownFields().asMap().isEmpty()
          || !picked.getMoves(i).equals(plan.getMove())
          || !plan.hasStepDelayMs()
          || plan.getStepDelayMs() < 0
          || plan.getCost() != 1
          || !(MoveBatchContract.validRoute(plan.getRoute())
              || !plan.getRefusalReason().isBlank())) {
        return false;
      }
    }
    return true;
  }
}
