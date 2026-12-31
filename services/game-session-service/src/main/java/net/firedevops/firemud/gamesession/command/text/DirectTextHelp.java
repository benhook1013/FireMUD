package net.firedevops.firemud.gamesession.command.text;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;

/**
 * What HELP says on an authenticated text connection: only the commands that work there, and in the
 * world also the topics its writers published.
 */
public final class DirectTextHelp {
  /** Where a player is, which decides the commands that HELP lists. */
  public enum Place {
    SIGNED_OUT,
    LOBBY,
    WORLD
  }

  private enum Entry {
    WORLDS("WORLDS", "List the worlds.", Place.SIGNED_OUT, Place.LOBBY),
    LOGIN(
        "LOGIN (browser) or LOGIN <email> <password> (Telnet)",
        "Sign in. In the browser, use LOGIN without arguments.",
        Place.SIGNED_OUT),
    REALMS("REALMS <world>", "Choose a world from WORLDS.", Place.LOBBY),
    JOIN("JOIN <world>", "Join the world you chose. You need this before PLAY.", Place.LOBBY),
    PLAY("PLAY <world>", "Enter the world you joined.", Place.LOBBY),
    LOOK("LOOK", "See where you are and the ways out.", Place.WORLD),
    MOVE(
        "MOVE <direction>",
        "Walk north, south, east, west, up or down. The direction alone works too, such as NORTH or N.",
        Place.WORLD),
    SAY("SAY <words>", "Speak to everyone here.", Place.WORLD),
    WHISPER("WHISPER <name> <words>", "Speak to one person here.", Place.WORLD),
    TELL("TELL <name> <words>", "Speak to one person anywhere in this world.", Place.WORLD),
    AFK(
        "AFK [ON|OFF]",
        "Mark yourself as away. AFK OFF or your next action clears it.",
        Place.WORLD),
    LOGOUT(
        "LOGOUT", "Leave and close the connection.", Place.SIGNED_OUT, Place.LOBBY, Place.WORLD),
    HELP("HELP [topic]", "Show this list, or read one topic.", Place.values());

    private final String usage;
    private final String text;
    private final List<Place> places;

    Entry(String usage, String text, Place... places) {
      this.usage = usage;
      this.text = text;
      this.places = List.of(places);
    }
  }

  private DirectTextHelp() {}

  /** The complete list for one place. Empty {@code topics} add no heading. */
  public static String list(Place place, Map<String, Topic> topics) {
    var lines = new ArrayList<>(List.of("Commands:"));
    for (var entry : Entry.values()) {
      if (entry.places.contains(place)) lines.add("- " + entry.usage + ": " + entry.text);
    }
    if (!topics.isEmpty()) {
      lines.add("Topics:");
      topics.forEach((key, topic) ->
          lines.add("- HELP " + key.toUpperCase(Locale.ROOT) + ": " + topic.title()));
    }
    return String.join("\n", lines);
  }

  /** A command first, by any word the parser knows, then a topic by its key or another name. */
  public static Optional<String> read(String word, Map<String, Topic> topics) {
    var command = TextCommandType.fromToken(word);
    for (var entry : Entry.values()) {
      if (entry.name().equals(command.name())) {
        return Optional.of(entry.usage + "\n" + entry.text);
      }
    }
    String name = word.toLowerCase(Locale.ROOT);
    return topics.entrySet().stream()
        .filter(entry -> entry.getKey().equals(name) || entry.getValue().aliases().contains(name))
        .findFirst()
        .map(entry -> entry.getValue().title() + "\n\n" + entry.getValue().body());
  }
}
