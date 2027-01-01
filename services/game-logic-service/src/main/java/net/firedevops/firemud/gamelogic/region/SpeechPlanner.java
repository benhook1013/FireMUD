package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionalWords.playerName;
import static net.firedevops.firemud.common.command.RegionalWords.sameName;

import java.util.List;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.SpeechPlan;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;

/** Only the connected, visible actors supplied for this instance can take part. */
final class SpeechPlanner {
  private SpeechPlanner() {}

  static void describeActor(MovePlan.Builder plan, List<ConnectedActor> actors) {
    var self = plan.getMove().getPlayer().getCharacterId();
    for (var actor : actors) {
      if (actor.getCharacterId().equals(self)) {
        plan.getPresentationBuilder().setActor(playerName(actor.getName()));
        return;
      }
    }
  }

  static void plan(MovePlan.Builder plan, List<ConnectedActor> actors) {
    var move = plan.getMove();
    var action = move.getAction();
    var kind = action.getKind();
    var listeners = SpeechPlan.newBuilder();
    ConnectedActor target = null;
    for (var actor : actors) {
      if (kind != Kind.KIND_TELL
          && actor.getRoomInstanceId() != move.getPlace().getRoomInstanceId()) continue;
      if (kind != Kind.KIND_SAY && !sameName(actor.getName(), action.getTarget())) continue;
      if (actor.getCharacterId().equals(move.getPlayer().getCharacterId())) {
        if (kind == Kind.KIND_SAY) continue;
        plan.setRefusalReason("MUTTER");
        return;
      }
      listeners.addListeners(actor.getCharacterId());
      target = actor;
    }
    if (kind == Kind.KIND_SAY) {
      if (listeners.getListenersCount() > 99) {
        plan.setRefusalReason("TOO_MANY_LISTENERS");
        return;
      }
    } else {
      if (target == null || listeners.getListenersCount() != 1) {
        plan.setRefusalReason(kind == Kind.KIND_TELL ? "NO_WORLD_PERSON" : "NO_LOCAL_PERSON");
        return;
      }
      plan.getPresentationBuilder()
          .setTarget(playerName(target.getName()))
          .setAway(target.getAway());
    }
    plan.setSpeech(listeners);
  }
}
