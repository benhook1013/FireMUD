package net.firedevops.firemud.gamesession.region;

import java.util.ArrayList;
import java.util.List;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;

/** Match only the subjects in the authorized room snapshot. */
final class RoomInspection {
  private RoomInspection() {}

  static boolean hasReference(String reference) {
    return reference.codePointCount(0, reference.length()) <= 128
        && !RegionalWords.singleLine(reference).isBlank();
  }

  static PlayerOutput output(
      String reference, List<RoomSubject> subjects, List<ConnectedActor> players) {
    if (!hasReference(reference)) return PlayerOutput.message("Usage: EXAMINE <name>");
    var query = RegionalWords.words(reference);
    var exact = new ArrayList<RoomSubject>();
    var partial = new ArrayList<RoomSubject>();
    for (var subject : subjects) {
      if (query.isEmpty()) {
        String typed = reference.strip();
        if (RegionalWords.sameName(subject.getName(), typed)
            || subject.getNamesList().stream()
                .anyMatch(alias -> RegionalWords.sameName(alias, typed))) {
          exact.add(subject);
        }
        continue;
      }
      var name = RegionalWords.words(subject.getName());
      if (name.equals(query)
          || subject.getNamesList().stream().map(RegionalWords::words).anyMatch(query::equals)) {
        exact.add(subject);
        continue;
      }
      var aliases = new ArrayList<>(name);
      subject.getNamesList().forEach(alias -> aliases.addAll(RegionalWords.words(alias)));
      if (aliases.containsAll(query)) partial.add(subject);
    }
    for (var player : players) {
      if (RegionalWords.sameName(player.getName(), reference.strip())) {
        String name = RegionalWords.playerName(player.getName());
        exact.add(RoomSubject.newBuilder().setName(name).setExamine(name + " is here.").build());
      }
    }
    var matches = exact.isEmpty() ? partial : exact;
    if (matches.isEmpty()) return PlayerOutput.message("You don't see that here.");
    if (matches.size() > 1) {
      var names = matches.stream().map(RoomSubject::getName).distinct().limit(5).toList();
      return PlayerOutput.message("Which do you mean? " + RegionalWords.join(names, "or") + ".");
    }
    var subject = matches.getFirst();
    return PlayerOutput.message(
        subject.getExamine().isEmpty()
            ? "You see nothing more about " + subject.getName() + "."
            : subject.getExamine());
  }
}
