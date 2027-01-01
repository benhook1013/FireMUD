package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.firedevops.firemud.common.authoring.WorldContent.Direction;
import net.firedevops.firemud.common.authoring.WorldContent.InvalidWorldContentException;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class WorldContentTest {
  private static final String SOURCE = WorldContentFixture.twoRoomsJson();

  @Test
  void readsRoomsWaysStartAndTopicsAndItsOwnCanonicalDocument() {
    var content = WorldContent.parse(SOURCE.getBytes(StandardCharsets.UTF_8));

    assertThat(content.start()).isEqualTo("hall");
    assertThat(content.zones()).isEqualTo(Map.of("house", "Test House"));
    assertThat(content.rooms().keySet()).containsExactly("garden", "hall");
    assertThat(content.rooms().get("hall").exits()).isEqualTo(Map.of(Direction.EAST, "garden"));
    assertThat(content.topics().get("garden").aliases()).containsExactly("lawn");
    var again = WorldContent.parse(content.canonicalJson());
    assertThat(again).isEqualTo(content);
    assertThat(again.canonicalJson()).isEqualTo(content.canonicalJson());
    assertThat(content.toString()).doesNotContain("Test");
  }

  @Test
  void ignoresOnlyWhatTheEngineDoesNotUseYet() {
    var planned =
        SOURCE
            .replaceFirst("\\{", "{\"step\": 1, \"things\": {}, \"people\": {}, \"defaults\": {},")
            .replace("\"exits\": {\"east\"", "\"features\": [\"x\"], \"exits\": {\"east\"");
    assertThat(WorldContent.parse(planned)).isEqualTo(WorldContentFixture.twoRooms());
  }

  /** Each refusal names the key and the rule. None repeats the text of the world. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "\"start\": \"hall\"|\"start\": \"attic\"|start: must be the key of a room",
        "\"start\": \"hall\"|\"start\": \"hall\", \"start\": \"hall\"|the file is not JSON with unique names",
        "\"start\": \"hall\"|\"start\": \"hall\", \"people\": {\"a\": {}}|people: not supported yet, so it must be empty",
        "\"start\": \"hall\"|\"start\": \"hall\", \"Test\": 1|the file: holds an unknown field",
        "{\"west\": \"hall\"}|{\"west\": \"attic\"}|room garden: exit west leads to no room",
        "{\"east\": \"garden\"}|{\"north\": \"garden\"}|room garden: exit west does not lead back",
        "{\"east\": \"garden\"}|{\"in\": \"garden\"}|room hall: exits use north, south, east, west, up and down",
        "\"name\": \"Test Hall\"|\"name\": \" \"|room hall: name is missing",
        "\"name\": \"Test Hall\"|\"name\": \"Test\\u001b[2J\"|room hall: name holds a control character",
        "\"zone\": \"house\"|\"zone\": \"yard\"|room garden: zone must be the key of a zone",
        "[\"lawn\"]|[\"n\"]|topic garden: n is a command",
        "[\"lawn\"]|[\"garden\"]|topic garden: garden names two topics",
        "[\"lawn\"]|[\"Test Lawn\"]|topic garden: an alias is not a lower-case word",
        "\"hall\": {|\"Test Hall\": {|rooms: keys use lower-case letters, digits and single hyphens",
      })
  void refusesByKeyAndRuleWithoutRepeatingTheText(String from, String to, String rule) {
    assertThat(SOURCE).contains(from);
    assertRefused(SOURCE.replace(from, to), rule);
  }

  @Test
  void aZoneBelongsToExactlyOneNamedOrDefaultRegion() {
    assertThat(WorldContentFixture.twoRooms().regions()).containsOnlyKeys("region");
    String declaration = "\"regions\":{\"ridge\":{\"name\":\"Test\",\"zones\":[\"house\"]}},";
    String file = SOURCE.replace("\"start\":", declaration + "\"start\":");
    var named = WorldContent.parse(file);
    assertThat(named.manifest().regions()).containsExactlyEntriesOf(Map.of("ridge", "Test"));
    assertRefused(file.replace("[\"house\"]", "[]"), "region ridge: list at least one zone");
    assertRefused(file.replace("[\"house\"]", "[\"field\"]"), "region ridge: unknown zone field");
    assertRefused(
        file.replace(
            "\"ridge\":", "\"plain\":{\"name\":\"Test\",\"zones\":[\"house\"]},\"ridge\":"),
        "region ridge: zone house is listed twice");
  }

  @Test
  void theInstallToolAndOwnerAgreeOnTheNamedDefaultRegionAndItsUnlistedZone() throws Exception {
    var file = java.nio.file.Path.of("src/test/resources/first-walk-regions.json");
    assertThat(WorldContent.parse(java.nio.file.Files.readAllBytes(file)).manifest().sourceDigest())
        .isEqualTo("sha256:d073c5239fa27fb84dc1900a9cabe070225dc0c49ef81fe25ed38dda178393d0");
  }

  @Test
  void boundariesKeepSourceExitsInBoundedDigestCheckedParts() {
    var content = WorldContentFixture.regional(2000);
    var header = content.manifest();
    assertThat(header.parts().size()).isGreaterThan(40);
    assertThat(header.parts().stream().mapToInt(WorldManifest.Part::bytes).max().orElseThrow())
        .isGreaterThan(260000);
    System.out.printf(
        "WORLD_SIZE source=%d header=%d parts=%d maxPart=%d exits=%d%n",
        content.canonicalJson().getBytes(StandardCharsets.UTF_8).length,
        header.canonicalJson().getBytes(StandardCharsets.UTF_8).length,
        header.parts().size(),
        header.parts().stream().mapToInt(WorldManifest.Part::bytes).max().orElseThrow(),
        header.exits());
    assertThat(header.zones()).isEqualTo(40);
    assertThat(header.regions()).containsOnlyKeys("north", "south", "region");
    assertThat(header.canonicalJson()).doesNotContain("Meadows", "r-1999");
    assertThat(WorldManifest.parse(header.canonicalJson())).isEqualTo(header);
    // Independent canonical JSON encoding of this fixture, including all cross-part destinations.
    assertThat(DevOperatorAction.sha256(header.canonicalJson().getBytes(StandardCharsets.UTF_8)))
        .isEqualTo("sha256:73921b5c29076eb96cf07ea40182c3e03b018701f97ec8b34d21211918433d01");
    var keys = new java.util.HashSet<String>();
    var refs = new java.util.ArrayList<WorldManifest.Part>();
    WorldManifest.split(
        content,
        (ref, bytes) -> {
          refs.add(ref);
          assertThat(bytes.length).isLessThanOrEqualTo(WorldManifest.MAX_PART_BYTES);
          ref.verify(bytes)
              .rooms()
              .forEach((key, room) -> {
                assertThat(keys.add(key)).isTrue();
                var exits = new java.util.HashMap<String, WorldManifest.Destination>();
                content
                    .rooms()
                    .get(key)
                    .exits()
                    .forEach((way, to) ->
                        exits.put(
                            way.word(),
                            new WorldManifest.Destination(regionOf(content, to), to)));
                assertThat(room.exits()).isEqualTo(exits);
              });
          bytes[0] ^= 1;
          assertThatThrownBy(() -> ref.verify(bytes))
              .isInstanceOf(InvalidWorldContentException.class)
              .hasMessageNotContaining("Meadows")
              .hasNoCause();
        });
    assertThat(keys).isEqualTo(content.rooms().keySet());
    assertThat(refs).isEqualTo(header.parts());
  }

  @Test
  void fiftyFullHelpBodiesStayOutOfTheHeader() {
    var topics = new java.util.TreeMap<String, Object>();
    for (int i = 0; i < 50; i++)
      topics.put(
          "topic-" + i,
          Map.of("title", "Topic", "aliases", java.util.List.of(), "body", "x".repeat(4000)));
    var json = new tools.jackson.databind.ObjectMapper();
    var root = (tools.jackson.databind.node.ObjectNode) json.readTree(SOURCE);
    root.set("topics", json.valueToTree(topics));
    var content = WorldContent.parse(json.writeValueAsString(root));
    assertThat(content.topics()).hasSize(50);
    assertThat(content.manifest().topicsBytes()).isBetween(200000, WorldManifest.MAX_PART_BYTES);
    assertThat(content.manifest().canonicalJson()).doesNotContain("topic-1");
  }

  @Test
  void refusesRoomsNobodyCanReach() {
    var apart =
        SOURCE.replace("{\"east\": \"garden\"}", "{}").replace("{\"west\": \"hall\"}", "{}");
    assertRefused(apart, "room garden: cannot be reached from the start");
  }

  @Test
  void refusesMoreThanItsBounds() {
    var topics = new StringBuilder();
    for (int topic = 0; topic < 34; topic++) {
      topics
          .append(topic == 0 ? "" : ",")
          .append("\"topic-")
          .append(topic)
          .append("\":{\"title\":\"t\",\"aliases\":[],\"body\":\"")
          .append("\\n".repeat(3999) + "x")
          .append("\"}");
    }
    assertRefused(
        "{\"start\":\"a\",\"zones\":{\"z\":\"Z\"},\"rooms\":{\"a\":{\"zone\":\"z\",\"name\":\"A\","
            + "\"description\":\"A\",\"exits\":{}}},\"topics\":{"
            + topics
            + "}}",
        "topics: larger than 262144 canonical bytes");
    assertThatThrownBy(() -> WorldContent.parse(new byte[WorldContent.MAX_FILE_BYTES + 1]))
        .isInstanceOf(InvalidWorldContentException.class);
    assertThatThrownBy(() -> WorldContent.parse(new byte[] {(byte) 0xff}))
        .isInstanceOf(InvalidWorldContentException.class)
        .hasMessage("the file is not UTF-8 text");
  }

  private static void assertRefused(String source, String rule) {
    assertThatThrownBy(() -> WorldContent.parse(source))
        .isInstanceOf(InvalidWorldContentException.class)
        .hasMessage(rule)
        .hasNoCause()
        .hasMessageNotContaining("Test");
  }

  private static String regionOf(WorldContent content, String room) {
    String zone = content.rooms().get(room).zone();
    return content.regions().entrySet().stream()
        .filter(region -> region.getValue().zones().contains(zone))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse("region");
  }
}
