package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.gamesession.text.RegionalText.render;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RegionalTextTest {
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "SAY|You say, \"Hello.\"|Ash says, \"Hello.\"",
        "WHISPER|You whisper to Bryn, \"Hello.\"|Ash whispers to you, \"Hello.\"",
        "TELL|You tell Bryn, \"Hello.\"|Ash tells you, \"Hello.\"",
      })
  void eachCommandHasSeparatePersonalAndObserverWording(String kind, String own, String other) {
    var line =
        RegionalLine.newBuilder().setKind(kind).setActor("Ash").setTarget("Bryn").setText("hello");
    assertThat(render(line.build())).isEqualTo(own);
    if (kind.equals("WHISPER") || kind.equals("TELL"))
      assertThat(render(line.setAway(true).build())).isEqualTo(own + " Bryn is away.");
    assertThat(render(line.setObserver(true).build())).isEqualTo(other);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "NO_LOCAL_PERSON|There is nobody here called that.",
        "NO_WORLD_PERSON|Nobody called that is here in the world right now.",
        "MUTTER|You mutter to yourself.",
        "TOO_MANY_LISTENERS|There are too many people here to be heard.",
        "NEVER|That may not have happened. Check before you try again.",
        "LOST_BEFORE_STAGING|You didn't do that, because an earlier step failed.",
      })
  void onlyTheActorSeesRefusals(String code, String expected) {
    var line = RegionalLine.newBuilder().setKind("TELL").setReason(code).setText("hello");
    assertThat(render(line.build())).isEqualTo(expected);
    assertThat(render(line.setObserver(true).build())).isEmpty();
  }

  @Test
  void departureUsesPersonalAndObserverWording() {
    var line = RegionalLine.newBuilder().setKind("LEAVE").setActor("Ash").setDirection("NORTH");
    assertThat(render(line.build())).isEqualTo("You leave north.");
    assertThat(render(line.setObserver(true).build())).isEqualTo("Ash leaves north.");
  }

  @Test
  void personalNotices() {
    assertThat(render(RegionalLine.newBuilder().setKind("AFK_ON").build()))
        .isEqualTo("You are marked as away.");
    assertThat(render(RegionalLine.newBuilder().setKind("AFK_OFF").build()))
        .isEqualTo("You are no longer marked as away.");
    assertThat(render(RegionalLine.newBuilder().setKind("MISSED").build()))
        .isEqualTo("You missed some of what happened.");
  }

  @Test
  void controlCharactersAndForgedNamesCannotStartAnotherLine() {
    var line =
        RegionalLine.newBuilder()
            .setKind("WHISPER")
            .setActor("Ash\r\nYou say")
            .setText("hello\u001b\u2028\u202eBryn?")
            .setObserver(true);
    assertThat(render(line.build())).isEqualTo("Someone whispers to you, \"Hello Bryn?\"");
    assertThat(render(line.setObserver(false).setTarget("Bryn\u001b").setAway(true).build()))
        .isEqualTo("You whisper to Someone, \"Hello Bryn?\" Someone is away.");
  }

  @Test
  void aRoomNamesItsPlayersAndCountsTheRest() {
    var ash = ConnectedActor.newBuilder().setName("Ash").setRoomInstanceId(101).build();
    var away = ash.toBuilder().setName("Bryn").setAway(true).build();
    assertThat(RegionalText.players(List.of(), 0)).isEmpty();
    assertThat(RegionalText.players(List.of(), 1)).isEqualTo("1 other is here.");
    assertThat(RegionalText.players(List.of(), 2)).isEqualTo("2 others are here.");
    assertThat(RegionalText.players(List.of(ash), 0)).isEqualTo("Ash is here.");
    assertThat(RegionalText.players(List.of(away), 0)).isEqualTo("Bryn (away) is here.");
    assertThat(RegionalText.players(List.of(ash, away), 0))
        .isEqualTo("Ash and Bryn (away) are here.");
    assertThat(RegionalText.players(List.of(ash), 1)).isEqualTo("Ash and 1 other are here.");
    assertThat(RegionalText.players(Collections.nCopies(20, ash), 12))
        .isEqualTo("Ash" + ", Ash".repeat(19) + " and 12 others are here.");
  }
}
