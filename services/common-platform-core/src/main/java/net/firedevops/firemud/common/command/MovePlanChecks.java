package net.firedevops.firemud.common.command;

import java.util.HashSet;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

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
      if (!(MoveBatchContract.validPick(turn.getOwner(), move)
              || validAction(turn.getOwner(), move))
          || !commands.add(move.getCommandId())
          || !actors.add(move.getPlayer().getCharacterId())) {
        return false;
      }
    }
    var seen = new HashSet<String>();
    for (var actor : request.getActorsList()) {
      if (!actor.getUnknownFields().asMap().isEmpty()
          || !MoveBatchContract.uuid(actor.getCharacterId())
          || !seen.add(actor.getCharacterId())
          || actor.getRoomInstanceId() <= 0
          || actor.getName().isBlank()) {
        return false;
      }
    }
    return true;
  }

  static boolean validAction(RegionOwner owner, PickedMove move) {
    var place = move.getPlace();
    return MoveBatchContract.validIdentity(owner, move)
        && move.getDirection().isEmpty()
        && place.getUnknownFields().asMap().isEmpty()
        && place.getRoomInstanceId() > 0
        && place.hasLocationVersion()
        && place.getLocationVersion() >= 0
        && place.getLifecycleEpoch() > 0
        && validAction(move.getAction());
  }

  public static boolean validAction(PlayerAction action) {
    if (!action.getUnknownFields().asMap().isEmpty()
        || (action.hasQuantity() && action.getQuantity() <= 0)) {
      return false;
    }
    if (ItemBatchContract.isItem(action.getKind())) {
      boolean container =
          action.getKind() == PlayerAction.Kind.PUT || action.getKind() == PlayerAction.Kind.TAKE;
      return action.getText().isEmpty()
          && action.getTarget().isEmpty()
          && (action.getKind() == PlayerAction.Kind.CREATE || !action.getItem().isBlank())
          && (container ? !action.getContainer().isBlank() : action.getContainer().isEmpty());
    }
    return (switch (action.getKind()) {
          case SAY -> action.getTarget().isEmpty();
          case WHISPER, TELL -> !action.getTarget().isBlank();
          default -> false;
        })
        && !action.hasQuantity()
        && action.getItem().isEmpty()
        && action.getContainer().isEmpty()
        && !action.getText().isBlank()
        && action.getText().codePointCount(0, action.getText().length()) <= 512
        && action.getText().codePoints().noneMatch(Character::isISOControl);
  }

  static boolean validPlan(MovePlan plan) {
    if (!plan.getUnknownFields().asMap().isEmpty() || plan.getCost() != 1) {
      return false;
    }
    var move = plan.getMove();
    if (!move.hasAction()) {
      return !plan.hasPresentation()
          && plan.hasStepDelayMs()
          && plan.getStepDelayMs() >= 0
          && (MoveBatchContract.validRoute(plan.getRoute()) || !plan.getRefusalReason().isBlank());
    }
    var action = move.getAction();
    var line = plan.getPresentation();
    if (plan.hasStepDelayMs()
        || !line.getText().isEmpty()
        || !line.getUnknownFields().asMap().isEmpty()
        || line.getObserver()
        || !action.getKind().name().equals(line.getKind())) {
      return false;
    }
    if (!plan.getRefusalReason().isBlank()) {
      return true;
    }
    if (ItemBatchContract.isItem(action.getKind())) {
      return plan.hasItem() && ItemBatchContract.validMutation(action, plan.getItem());
    }
    var speech = plan.getSpeech();
    return plan.hasSpeech()
        && speech.getUnknownFields().asMap().isEmpty()
        && (action.getKind() == PlayerAction.Kind.SAY
            ? speech.getListenersCount() <= 99
            : speech.getListenersCount() == 1);
  }

  private static boolean listenersMatch(PlanMovesRequest picked, MovePlan plan) {
    var move = plan.getMove();
    var action = move.getAction();
    var listeners = new HashSet<String>();
    for (var actor : picked.getActorsList()) {
      if (!actor.getCharacterId().equals(move.getPlayer().getCharacterId())
          && (action.getKind() == PlayerAction.Kind.TELL
              || actor.getRoomInstanceId() == move.getPlace().getRoomInstanceId())
          && (action.getKind() == PlayerAction.Kind.SAY
              || actor.getName().equalsIgnoreCase(action.getTarget()))) {
        listeners.add(actor.getCharacterId());
      }
    }
    return listeners.size() == plan.getSpeech().getListenersCount()
        && listeners.equals(new HashSet<>(plan.getSpeech().getListenersList()));
  }

  public static boolean matches(PlanMovesRequest picked, PlanMovesResponse plans) {
    if (!plans.getUnknownFields().asMap().isEmpty()
        || !picked.getTurn().equals(plans.getTurn())
        || plans.getPlansCount() != picked.getMovesCount()) {
      return false;
    }
    for (int i = 0; i < plans.getPlansCount(); i++) {
      var plan = plans.getPlans(i);
      if (!picked.getMoves(i).equals(plan.getMove())
          || !validPlan(plan)
          || (plan.hasSpeech() && !listenersMatch(picked, plan))) {
        return false;
      }
    }
    return true;
  }
}
