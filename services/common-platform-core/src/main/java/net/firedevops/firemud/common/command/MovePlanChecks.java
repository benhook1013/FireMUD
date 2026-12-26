package net.firedevops.firemud.common.command;

import java.util.HashSet;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;

/** Validate both sides of planning before a route read or a seal transaction. */
public final class MovePlanChecks {
  private MovePlanChecks() {}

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
