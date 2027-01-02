package net.firedevops.firemud.common.command;

import java.util.ArrayList;
import java.util.List;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.v1.PickedMove;

/** One name rule for a visible subject, including an exact connected player name. */
public final class InspectionNames {
  private InspectionNames() {}

  public static String player(PlanMovesRequest turn, PickedMove move) {
    var actor = move.getPlayer().getCharacterId();
    return turn.getActorsList().stream()
        .filter(player -> !player.getCharacterId().equals(actor))
        .filter(player -> player.getRoomInstanceId() == move.getPlace().getRoomInstanceId())
        .filter(player -> RegionalWords.sameName(player.getName(), move.getAction().getItem()))
        .map(player -> player.getName())
        .findFirst()
        .orElse("");
  }

  /** Position in the supplied visible subjects, or a complete reader-facing reply. */
  public record Match(int index, String reply) {}

  public static Match match(String target, List<RoomSubject> subjects, String playerName) {
    var query = RegionalWords.words(target);
    var exact = new ArrayList<Integer>();
    var partial = new ArrayList<Integer>();
    for (int index = 0; index < subjects.size(); index++) {
      var subject = subjects.get(index);
      if (query.isEmpty()) {
        String typed = target.strip();
        if (RegionalWords.sameName(subject.getName(), typed)
            || subject.getNamesList().stream()
                .anyMatch(alias -> RegionalWords.sameName(alias, typed))) {
          exact.add(index);
        }
        continue;
      }
      var name = RegionalWords.words(subject.getName());
      if (name.equals(query)
          || subject.getNamesList().stream().map(RegionalWords::words).anyMatch(query::equals)) {
        exact.add(index);
        continue;
      }
      var aliases = new ArrayList<>(name);
      subject.getNamesList().forEach(alias -> aliases.addAll(RegionalWords.words(alias)));
      if (aliases.containsAll(query)) partial.add(index);
    }
    if (exact.isEmpty() && !playerName.isEmpty())
      return new Match(-1, RegionalWords.playerName(playerName) + " is here.");
    var candidates = exact.isEmpty() ? partial : exact;
    if (candidates.isEmpty()) return new Match(-1, "You don't see that here.");
    if (candidates.size() == 1 && playerName.isEmpty()) return new Match(candidates.getFirst(), "");
    var choices = new ArrayList<String>();
    for (int index : candidates) choices.add(subjects.get(index).getName());
    if (!playerName.isEmpty()) choices.add(RegionalWords.playerName(playerName));
    return new Match(
        -1,
        "Which do you mean? "
            + RegionalWords.join(choices.stream().distinct().limit(5).toList(), "or")
            + ".");
  }
}
