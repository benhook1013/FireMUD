package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.gamesession.text.RegionalText.render;
import static org.assertj.core.api.Assertions.assertThat;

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
}
