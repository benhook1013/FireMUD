package net.firedevops.firemud.common.testing;

import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldContent.InvalidWorldContentException;

/** Small made-up worlds. The words of a real game never belong in this repository. */
public final class WorldContentFixture {
  private WorldContentFixture() {}

  /** Two rooms, one step apart, and one HELP topic with another name. */
  public static WorldContent twoRooms() {
    return WorldContent.parse(twoRoomsJson());
  }

  public static String twoRoomsJson() {
    return """
    {
      "start": "hall",
      "zones": {"house": "Test House"},
      "rooms": {
        "hall": {
          "zone": "house",
          "name": "Test Hall",
          "description": "A plain hall. A door leads east.",
          "exits": {"east": "garden"}
        },
        "garden": {
          "zone": "house",
          "name": "Test Garden",
          "description": "A plain garden. The door is west.",
          "exits": {"west": "hall"}
        }
      },
      "topics": {
        "garden": {
          "title": "The test garden",
          "aliases": ["lawn"],
          "body": "It lies east of the hall.\\nThat is all."
        }
      }
    }
    """;
  }

  /** A grid of this many rooms, with as much of this text as a world that size may hold. */
  public static WorldContent largest(int count, String text) {
    int width = 4;
    var rooms = new StringBuilder();
    for (int room = 0; room < count; room++) {
      var ways = new StringBuilder();
      if (room % width > 0) way(ways, "west", room - 1);
      if (room % width < width - 1 && room + 1 < count) way(ways, "east", room + 1);
      if (room >= width) way(ways, "north", room - width);
      if (room + width < count) way(ways, "south", room + width);
      if (room > 0) rooms.append(',');
      rooms
          .append("\"room-")
          .append(room)
          .append("\":{\"zone\":\"zone\",\"name\":\"Room ")
          .append(room)
          .append("\",\"description\":\"TEXT\",\"exits\":{")
          .append(ways)
          .append("}}");
    }
    String json =
        "{\"start\":\"room-0\",\"zones\":{\"zone\":\"Zone\"},\"rooms\":{"
            + rooms
            + "},\"topics\":{}}";
    var largest = WorldContent.parse(json.replace("TEXT", "x"));
    for (int length = 10; ; length += 10) {
      try {
        largest = WorldContent.parse(json.replace("TEXT", text.repeat(length)));
      } catch (InvalidWorldContentException tooMuch) {
        return largest;
      }
    }
  }

  private static void way(StringBuilder ways, String direction, int room) {
    if (!ways.isEmpty()) ways.append(',');
    ways.append('"').append(direction).append("\":\"room-").append(room).append('"');
  }
}
