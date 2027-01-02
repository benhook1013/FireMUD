package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
  void thingsReturnsDetachedSnapshotsWithTheSamePublishedContent() {
    var content = WorldContent.parse(WorldContentFixture.villageJson());
    var first = content.things();
    var second = content.things();

    assertThat(second).isNotSameAs(first);
    assertThat(second.population()).isNotSameAs(first.population());
    assertThat(second.things()).isEqualTo(first.things());
    assertThat(second.population().people()).isEqualTo(first.population().people());
    assertThat(second.population().fixed()).isEqualTo(first.population().fixed());
    assertThat(second.canonicalBytes()).containsExactly(first.canonicalBytes());
    assertThat(second.digest()).isEqualTo(first.digest());
    assertThat(WorldThings.fromStored(second.canonicalBytes()).digest()).isEqualTo(first.digest());
  }

  @Test
  void publicationKeepsPeopleFixedObjectsAndExamineTextInTheReviewedPart() {
    var source = WorldContentFixture.villageJson();
    var content = WorldContent.parse(source);
    var part = content.things();
    var stored = WorldThings.fromStored(part.canonicalBytes());
    assertThat(stored.things()).containsOnlyKeys("tag");
    assertThat(stored.population().people())
        .singleElement()
        .satisfies(entry -> {
          assertThat(entry.room()).isEqualTo("hall");
          assertThat(entry.definition()).contains("Good day.", "player:ready", "has:tag");
          assertThat(entry.toString()).doesNotContain("Good day.");
        });
    assertThat(stored.population().fixed())
        .singleElement()
        .satisfies(entry -> {
          assertThat(entry.room()).isEqualTo("garden");
          assertThat(entry.definition()).contains("It has a needle.");
        });
    assertThat(WorldContent.parse(content.canonicalJson()).manifest())
        .isEqualTo(content.manifest());
    assertThat(new String(stored.canonicalBytes(), StandardCharsets.UTF_8))
        .contains("It is round.", "No answer.");
    for (var text : java.util.List.of("No answer.", "It is round.", "It has a needle.", "A nod.")) {
      var changed = WorldContent.parse(source.replace(text, "Changed."));
      assertThat(changed.manifest()).isNotEqualTo(content.manifest());
      assertThat(changed.things().digest()).isNotEqualTo(part.digest());
    }
  }

  @Test
  void refusesIncompleteOrContradictoryDefinitionsBeforePublication() {
    var source = WorldContentFixture.villageJson();
    for (String bad :
        java.util.List.of(
            source.replace("\"room\":\"hall\"", "\"room\":\"missing\""),
            source.replace("\"room\":\"garden\"", "\"room\":\"missing\""),
            source.replace("has:tag", "has:dial"),
            source.replace("A nod.", "A\\u0001nod."),
            source.replace("\"tag\":1", "\"dial\":1"),
            source.replace(
                "{\"say\":\"An attendant waits.\"}",
                "{\"when\":[\"has:tag\"],\"say\":\"Hidden.\"}"))) {
      assertThatThrownBy(() -> WorldContent.parse(bad))
          .isInstanceOf(InvalidWorldContentException.class);
    }
  }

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

  /** The install tool works this out by itself, and its own test expects the same value. */
  @Test
  void theInstallToolsExampleWorldHasTheDigestThatToolExpects() throws Exception {
    var example = Path.of("../../dev-tools/hosted/account-bootstrap/first-walk/example-world.json");
    assertThat(WorldContent.parse(Files.readAllBytes(example)).manifest().sourceDigest())
        .isEqualTo("sha256:d35a5f3138ec9579656edac8e3158a1a658653e7805237df7e46be5c31ac604c");
  }

  /** Each refusal names the key and the rule. None repeats the text of the world. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "\"start\": \"hall\"|\"start\": \"attic\"|start: must be the key of a room",
        "\"start\": \"hall\"|\"start\": \"hall\", \"start\": \"hall\"|the file is not JSON with unique names",
        "\"start\": \"hall\"|\"start\": \"hall\", \"people\": {\"a\": {}}|person a: name is missing",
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
  void wholeItemCountsAndSearchableAliasesSurvivePreparation() throws Exception {
    var source = Files.readString(Path.of("src/test/resources/first-walk-things.json"));
    var world = WorldContent.parse(source);
    assertThat(world.manifest().sourceDigest())
        .isEqualTo("sha256:44db88b842a8e3042d5acef216b9ebf4fae51f2889c4082b316f0b4c71d630ff");
    assertThat(WorldContent.parse(source.replace("1.0", "1").replace("5e0", "5"))).isEqualTo(world);
    assertThat(world.things().things().get("tile").names()).containsExactly("tile");
    String tile = source.replace("[\"tile\"]", "[\"A\"]");
    assertRefused(tile, "thing tile: name, plural or names must supply a searchable word");
    var plural = tile.replace("\"name\": \"A\"", "\"name\": \"A\", \"plural\": \"tiles\"");
    assertThat(WorldContent.parse(plural).things().things().get("tile").plural())
        .isEqualTo("tiles");
  }

  @Test
  void readsWhatStartsWhereAndKeepsItOutOfTheHeader() {
    var content = WorldContentFixture.twoRoomsWithThings();
    var things = content.things();

    assertThat(things.things().keySet()).containsExactly("bag", "cloak", "coin", "lamp");
    assertThat(things.things().get("coin").plural()).isEqualTo("copper coins");
    assertThat(things.things().get("coin").starts()).isEqualTo(Map.of("hall", 10));
    assertThat(things.things().get("bag").holds()).isEqualTo(5);
    assertThat(WorldContent.parse(content.canonicalJson())).isEqualTo(content);
    assertThat(WorldThings.fromStored(things.canonicalBytes()).digest()).isEqualTo(things.digest());

    var header = content.manifest();
    assertThat(header.canonicalJson()).contains(things.digest()).doesNotContain("lamp");
    assertThat(WorldManifest.parse(header.canonicalJson())).isEqualTo(header);
    assertThat(header).isNotEqualTo(WorldContentFixture.twoRooms().manifest());
    var spaced =
        (new String(things.canonicalBytes(), StandardCharsets.UTF_8) + " ")
            .getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> WorldThings.fromStored(spaced))
        .hasMessage("Stored things are not canonical");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "{\"hall\": 10}|{\"attic\": 10}|thing coin: starts in an unknown room",
        "{\"hall\": 10}|{\"hall\": 0}|thing coin: starts in hall must be a number from 1 to 1000000",
        "{\"hall\": 10}|{\"hall\": 1.5}|thing coin: starts in hall must be a number from 1 to 1000000",
        "\"stacks\": true|\"stacks\": true, \"holds\": 2|thing coin: a thing that stacks can't hold things or be worn",
        "\"stacks\": true|\"stacks\": true, \"worn\": \"back\"|thing coin: a thing that stacks can't hold things or be worn",
        "\"plural\": \"copper coins\",||thing coin: a thing that stacks needs a plural",
        "\"holds\": 5|\"holds\": 201|thing bag: holds must be a number from 1 to 200",
        "\"holds\": 5|\"holds\": 5, \"room\": \"hall\"|thing bag: a fixed thing cannot be carried or have starts",
        "\"holds\": 5|\"holds\": 5, \"carry\": false|the file is not JSON with unique names",
        "\"holds\": 5|\"holds\": 5, \"weight\": 2|thing bag: holds an unknown field",
        "[\"lamp\"]|[]|thing lamp: names must list 1 to 20 words",
        "a brass lamp|a brass l\u00e4mp|thing lamp: name uses a character outside plain ASCII",
        "\"lamp\": {|\"Lamp\": {|things: keys use lower-case letters, digits and single hyphens",
      })
  void refusesAThingByKeyAndRuleWithoutRepeatingItsText(String from, String to, String rule) {
    String source = WorldContentFixture.twoRoomsWithThingsJson();
    assertThat(source).contains(from);
    assertRefused(source.replace(from, to == null ? "" : to), rule);
  }

  @Test
  void refusesMoreThingsThanARoomOrALaunchCanTake() {
    String source = WorldContentFixture.twoRoomsWithThingsJson();
    assertRefused(
        source.replace("\"carry\": true, \"starts\": {\"hall\": 1}", "\"starts\": {}"),
        "thing lamp: carry must be true");
    // The coins are one stack, and the other three things are already there.
    assertThat(
            WorldContent.parse(source.replaceFirst("\\{\"hall\": 1\\}", "{\"hall\": 197}"))
                .things()
                .things()
                .get("lamp")
                .starts())
        .containsEntry("hall", 197);
    assertRefused(
        source.replaceFirst("\\{\"hall\": 1\\}", "{\"hall\": 198}"),
        "room hall: more than 200 things start here");
  }

  @Test
  void refusesMoreThingsThanTheWholeLaunchCanTake() {
    String source = WorldContentFixture.regional(51).canonicalJson();
    var starts = new java.util.StringJoiner(",");
    for (int room = 0; room < 50; room++) {
      starts.add("\"r-" + room + "\":200");
    }
    String things =
        "{\"things\":{\"lamp\":{\"name\":\"a brass lamp\","
            + "\"names\":[\"lamp\"],\"carry\":true,\"starts\":{";
    String suffix = "}}},";
    String atLimit = source.replaceFirst("\\{", things + starts + suffix);
    assertThat(
            WorldContent.parse(atLimit).things().things().get("lamp").starts().values().stream()
                .mapToInt(Integer::intValue)
                .sum())
        .isEqualTo(10_000);
    starts.add("\"r-50\":1");
    assertRefused(
        source.replaceFirst("\\{", things + starts + suffix),
        "things: more than 10000 start in this world");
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
        .isEqualTo("sha256:f911a5e44f63496398eae076c089170718cd0101827c43ac8611328608845299");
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
                            way.word(), new WorldManifest.Destination(regionOf(content, to), to)));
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
