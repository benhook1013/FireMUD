package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.common.command.RegionalWords.playerName;
import static net.firedevops.firemud.common.command.RegionalWords.sameName;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import net.firedevops.firemud.gamesession.v1.RegionalLine;

/** One immutable line per audience. Only a successful finish may publish it. */
public final class RegionalAudience {
  private RegionalAudience() {}

  public static Map<String, RegionalLine> observers(
      List<ConnectedActor> before, List<ConnectedActor> after, MovePlan plan) {
    if (plan.hasRefusalReason() || !plan.getPresentation().getReason().isEmpty()) return Map.of();
    var move = plan.getMove();
    // The sealed plan names the speaker, who may have disconnected since.
    if (plan.hasSpeech())
      return commandName(move.getAction().getKind()).equals(plan.getPresentation().getKind())
          ? speech(before, plan, plan.getPresentation().toBuilder().setObserver(true).build())
          : Map.of();
    String self = move.getPlayer().getCharacterId();
    long room =
        plan.hasRoute()
            ? plan.getRoute().getFromRoomInstanceId()
            : move.getPlace().getRoomInstanceId();
    var actor =
        before.stream()
            .filter(a -> a.getCharacterId().equals(self) && a.getRoomInstanceId() == room)
            .findFirst();
    if (actor.isEmpty()) return Map.of();
    var line =
        plan.getPresentation().toBuilder()
            .setActor(playerName(actor.get().getName()))
            .setObserver(true);
    if (plan.hasRoute()) return movement(before, after, plan, line);
    var kind = move.getAction().getKind();
    if (!plan.hasItem() || kind == Kind.KIND_CREATE || !commandName(kind).equals(line.getKind()))
      return Map.of();
    var occupants = room(before, room);
    occupants.remove(self);
    var result = new HashMap<String, RegionalLine>();
    var item = line.build();
    for (String id : occupants) result.put(id, item);
    return result;
  }

  private static Map<String, RegionalLine> speech(
      List<ConnectedActor> before, MovePlan plan, RegionalLine line) {
    var move = plan.getMove();
    var action = move.getAction();
    var kind = action.getKind();
    if (kind != Kind.KIND_SAY && kind != Kind.KIND_WHISPER && kind != Kind.KIND_TELL)
      return Map.of();
    var sealed = new HashSet<>(plan.getSpeech().getListenersList());
    if (sealed.size() != plan.getSpeech().getListenersCount()
        || sealed.size() > 99
        || (kind != Kind.KIND_SAY && sealed.size() != 1)) return Map.of();
    var result = new HashMap<String, RegionalLine>();
    for (var listener : before) {
      if (listener.getCharacterId().equals(move.getPlayer().getCharacterId())) continue;
      if (kind != Kind.KIND_TELL
          && listener.getRoomInstanceId() != move.getPlace().getRoomInstanceId()) continue;
      if (kind != Kind.KIND_SAY && !sameName(listener.getName(), action.getTarget())) continue;
      // A person joining or disconnecting after seal cannot add a recipient or silence the
      // remaining room. A private name must still resolve to the one sealed character.
      if (sealed.contains(listener.getCharacterId())) result.put(listener.getCharacterId(), line);
      else if (kind != Kind.KIND_SAY) return Map.of();
    }
    return result;
  }

  private static Map<String, RegionalLine> movement(
      List<ConnectedActor> before,
      List<ConnectedActor> after,
      MovePlan plan,
      RegionalLine.Builder line) {
    var move = plan.getMove();
    long from = plan.getRoute().getFromRoomInstanceId();
    long to = plan.getRoute().getToRoomInstanceId();
    var staying = room(before, from);
    var leaving = line.setDirection(move.getDirection()).setKind("LEAVE").build();
    var arriving = line.setKind("ARRIVE").build();
    var result = new HashMap<String, RegionalLine>();
    for (var actor : after) {
      if (actor.getRoomInstanceId() == from && staying.contains(actor.getCharacterId()))
        result.put(actor.getCharacterId(), leaving);
    }
    for (String id : room(after, to)) result.put(id, arriving);
    result.remove(move.getPlayer().getCharacterId());
    return result;
  }

  private static HashSet<String> room(List<ConnectedActor> actors, long room) {
    var ids = new HashSet<String>();
    for (var actor : actors) {
      if (actor.getRoomInstanceId() == room) ids.add(actor.getCharacterId());
      if (ids.size() > 100) return new HashSet<>();
    }
    return ids;
  }
}
