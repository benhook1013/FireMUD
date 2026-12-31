package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionalWords.playerName;
import static net.firedevops.firemud.common.command.RegionalWords.singleLine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.presentation.SpeechPresentationNormalizer;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionalLine;

/** Public text boundary for both transports. Never show exception details or an unknown code. */
public final class RegionalText {
  public static final String UNAVAILABLE = "You can't do that right now.";
  private static final String UNKNOWN = "That may not have happened. Check before you try again.";

  private RegionalText() {}

  public static PlayerAction parse(TextCommand command) {
    return RegionalInput.parse(command);
  }

  public static String render(RegionalLine line) {
    boolean observer = line.getObserver();
    if (!line.getReason().isEmpty()) return observer ? "" : refusal(line.getReason());
    String who = observer ? playerName(line.getActor()) : "You";
    return switch (line.getKind()) {
      case "SAY", "WHISPER", "TELL" -> speech(line, who);
      case "LEAVE" ->
          who
              + (observer ? " leaves " : " leave ")
              + singleLine(line.getDirection()).toLowerCase(Locale.ROOT)
              + ".";
      case "ARRIVE" -> who + arrival(line.getDirection());
      case "AFK_ON" -> observer ? "" : "You are marked as away.";
      case "AFK_OFF" -> observer ? "" : "You are no longer marked as away.";
      case "MISSED" -> observer ? "" : "You missed some of what happened.";
      default -> observer ? "" : refusal(line.getKind());
    };
  }

  private static String arrival(String direction) {
    String opposite =
        switch (direction.toUpperCase(Locale.ROOT)) {
          case "NORTH" -> "south";
          case "SOUTH" -> "north";
          case "EAST" -> "west";
          case "WEST" -> "east";
          case "UP" -> "below";
          case "DOWN" -> "above";
          default -> "";
        };
    if (opposite.isEmpty()) return " arrives.";
    return " arrives from "
        + (opposite.equals("below") || opposite.equals("above") ? "" : "the ")
        + opposite
        + ".";
  }

  private static String speech(RegionalLine line, String who) {
    String target = playerName(line.getTarget());
    boolean observer = line.getObserver();
    String verb =
        switch (line.getKind()) {
          case "WHISPER" -> observer ? " whispers to you" : " whisper to " + target;
          case "TELL" -> observer ? " tells you" : " tell " + target;
          default -> observer ? " says" : " say";
        };
    String text = SpeechPresentationNormalizer.normalize(RegionalWords.speech(line.getText()));
    String away =
        !observer && line.getAway() && !line.getKind().equals("SAY")
            ? " " + target + " is away."
            : "";
    return who + verb + ", \"" + text + "\"" + away;
  }

  /** The other players a LOOK shows, by name, and how many more are there. */
  public static String players(List<ConnectedActor> named, int more) {
    var names = new ArrayList<String>();
    for (var actor : named)
      names.add(playerName(actor.getName()) + (actor.getAway() ? " (away)" : ""));
    if (more > 0) names.add(more + (more == 1 ? " other" : " others"));
    if (names.isEmpty()) return "";
    return RegionalWords.join(names, "and")
        + (names.size() == 1 && more <= 1 ? " is here." : " are here.");
  }

  static String refusal(String reason) {
    return switch (reason) {
      case "NO_LOCAL_PERSON" -> "There is nobody here called that.";
      case "NO_WORLD_PERSON" -> "Nobody called that is here in the world right now.";
      case "MUTTER" -> "You mutter to yourself.";
      case "SAY_WHAT" -> "Say what?";
      case "WHISPER_WHAT" -> "Whisper what to whom?";
      case "TELL_WHAT" -> "Tell whom what?";
      case "TOO_LONG" -> "That's too long to say.";
      case "TOO_MANY_LISTENERS" -> "There are too many people here to be heard.";
      case "LOST_BEFORE_STAGING" -> "You didn't do that, because an earlier step failed.";
      // None of these changed anything.
      case "PLACE_UNCONFIRMED" -> UNAVAILABLE;
      default -> UNKNOWN;
    };
  }
}
