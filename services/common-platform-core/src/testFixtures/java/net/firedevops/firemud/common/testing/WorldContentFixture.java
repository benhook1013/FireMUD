package net.firedevops.firemud.common.testing;

import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldContent.InvalidWorldContentException;
import net.firedevops.firemud.common.gamedesign.TemplateConfigSourceValues;

/** Small made-up worlds. The words of a real game never belong in this repository. */
public final class WorldContentFixture {
  private WorldContentFixture() {}

  /** Two rooms, one step apart, and one HELP topic with another name. */
  public static WorldContent twoRooms() {
    return WorldContent.parse(twoRoomsJson());
  }

  /** A binding with a real template payload for tests that do not run Game Design. */
  public static DraftCommitBinding reviewed(
      DevInitialDraftCreationReceipt initial, WorldContent content) {
    var version = initial.target().canonicalVersionId().toString();
    var config =
        """
        {"schemaVersion":1,"baseVersionId":"%s","world":{"regions":[],"rooms":[]},\
         "entity":{"items":[],"npcs":[]},"gameLogic":{"inputs":[]},\
         "automation":{"scripts":[],"scriptPatch":{"presence":"ABSENT"}},\
         "supportedSettings":[],"content":%s}\
        """
            .formatted(version, content.canonicalJson());
    var payload =
        TemplateConfigSourceValues.createPayload(
            "Test world", new TemplateConfigSourceValues.Config(config));
    var scope = TemplateConfigSourceValues.SCOPE;
    return DraftCommitBinding.create(
        initial.target(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "genesis:" + initial.genesisReceiptId(),
        List.of(
            new RevisionPayload("0", UUID.randomUUID(), Owner.GAME_DESIGN_CONTROL_PLANE, payload),
            new RevisionPayload("1", UUID.randomUUID(), Owner.WORLD_MANAGEMENT, "{}")),
        List.of(
            new AffectedUnit(
                Owner.GAME_DESIGN_CONTROL_PLANE,
                scope,
                version,
                scope,
                TemplateConfigSourceValues.SCOPE_ID,
                "0"),
            new AffectedUnit(
                Owner.WORLD_MANAGEMENT, "REGION", "region", "AGGREGATE", "region", "0")));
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
