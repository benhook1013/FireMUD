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
  void refusesRoomsNobodyCanReach() {
    var apart =
        SOURCE.replace("{\"east\": \"garden\"}", "{}").replace("{\"west\": \"hall\"}", "{}");
    assertRefused(apart, "room garden: cannot be reached from the start");
  }

  @Test
  void refusesMoreThanItsBounds() {
    var topics = new StringBuilder();
    for (int topic = 0; topic < 21; topic++) {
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
        "the world is too large to publish: its size is 422875, at most 327680");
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
}
