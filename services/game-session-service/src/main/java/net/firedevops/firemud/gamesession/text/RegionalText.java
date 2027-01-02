package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionalWords.item;
import static net.firedevops.firemud.common.command.RegionalWords.join;
import static net.firedevops.firemud.common.command.RegionalWords.playerName;
import static net.firedevops.firemud.common.command.RegionalWords.singleLine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse;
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

  public static String inventory(ResolveInventoryResponse response) {
    var carried = new ArrayList<String>();
    var worn = new ArrayList<String>();
    for (var fact : response.getItemsList()) {
      if (fact.getHolder() != ItemFact.Holder.HOLDER_CARRIED) continue;
      var kind = fact.getKind();
      var list = fact.getWornWhere().isEmpty() ? carried : worn;
      list.add(item(kind.getName(), kind.getPlural(), fact.getQuantity()));
    }
    String holding = carried.isEmpty() ? "nothing" : join(carried, "and");
    return "You are carrying "
        + holding
        + "."
        + (worn.isEmpty() ? "" : "\nYou are wearing " + join(worn, "and") + ".");
  }

  public static String render(RegionalLine line) {
    boolean observer = line.getObserver();
    if (!line.getReason().isEmpty())
      return observer ? "" : refusal(line.getReason(), line.getChoicesList());
    String who = observer ? playerName(line.getActor()) : "You";
    String thing = item(line.getItem(), line.getPlural(), line.getQuantity());
    String container = singleLine(line.getContainer());
    return switch (line.getKind()) {
      case "SAY", "WHISPER", "TELL" -> speech(line, who);
      case "EXAMINE" -> observer ? "" : line.getText();
      case "GET" -> who + (observer ? " picks up " : " pick up ") + thing + ".";
      case "DROP" -> who + (observer ? " drops " : " drop ") + thing + ".";
      case "PUT" -> who + (observer ? " puts " : " put ") + thing + " in " + container + ".";
      case "TAKE" -> who + (observer ? " takes " : " take ") + thing + " from " + container + ".";
      case "WEAR" -> who + (observer ? " puts on " : " put on ") + thing + ".";
      case "REMOVE" -> who + (observer ? " takes off " : " take off ") + thing + ".";
      case "LEAVE" ->
          who
              + (observer ? " leaves " : " leave ")
              + singleLine(line.getDirection()).toLowerCase(Locale.ROOT)
              + ".";
      case "ARRIVE" -> who + arrival(line.getDirection());
      case "AFK_ON" -> observer ? "" : "You are marked as away.";
      case "AFK_OFF" -> observer ? "" : "You are no longer marked as away.";
      case "MISSED" -> observer ? "" : "You missed some of what happened.";
      default -> observer ? "" : refusal(line.getKind(), line.getChoicesList());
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

  static String refusal(String reason, List<String> choices) {
    return switch (reason) {
      case "MISSING_HERE" -> "You don't see that here.";
      case "NOT_CARRIED" -> "You aren't carrying that.";
      case "NOT_WORN" -> "You aren't wearing that.";
      case "NOT_INSIDE" -> "That isn't in there.";
      case "AMBIGUOUS" ->
          "Which do you mean: "
              + join(choices.stream().map(RegionalWords::singleLine).toList(), "or")
              + "?";
      case "OUT_OF_USE" -> "You can't use that any more.";
      case "NOT_PORTABLE" -> "That isn't something you can take.";
      case "NOT_ENOUGH" -> "There aren't that many.";
      case "ITEM_CHANGED" -> "Someone else got to it first.";
      case "NOT_CONTAINER" -> "You can't put things in that.";
      case "NOT_WEARABLE" -> "You can't wear that.";
      case "SLOT_TAKEN" -> "You're already wearing something there.";
      case "WORN" -> "Take it off first.";
      case "CARRY_FULL" -> "You can't carry any more.";
      case "GROUND_FULL" -> "There's no room to put that down here.";
      case "CONTAINER_FULL" -> "It's full.";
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
      case "ITEM_UNAVAILABLE", "ITEMS_UNREADABLE", "PLACE_UNCONFIRMED" -> UNAVAILABLE;
      default -> UNKNOWN;
    };
  }
}
