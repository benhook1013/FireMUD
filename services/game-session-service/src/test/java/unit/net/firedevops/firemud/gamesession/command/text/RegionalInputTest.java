package net.firedevops.firemud.gamesession.command.text;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.gamesession.text.RegionalText;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RegionalInputTest {
  private final TextCommandParser parser = new TextCommandParser();

  private PlayerAction parse(String line) {
    var action = RegionalText.parse(parser.parse(line));
    assertThat(MovePlanChecks.validAction(action)).isTrue();
    return action;
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "SAY|Say what?",
        "WHISPER Bryn|Whisper what to whom?",
        "TELL|Tell whom what?",
      })
  void badInputReturnsOnlyFixedPlayerText(String line, String refusal) {
    assertThatThrownBy(() -> parse(line))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(refusal)
        .hasNoCause();
  }

  @ParameterizedTest
  @CsvSource({"SAY hello, 1, SAY", "WHISPER Bryn hello, 2, WHISPER", "TELL Bryn hello, 3, TELL"})
  void commandsKeepTheirWireNumbersAndPlainVerbs(String input, int number, String verb) {
    var action = parse(input);
    assertThat(action.getKindValue()).isEqualTo(number);
    assertThat(commandName(action.getKind())).isEqualTo(verb);
  }

  @Test
  void speechIsOneLineBeforeSavingAndLengthIsMeasuredInCodePoints() {
    assertThat(parse("SAY\thello\r\nBryn\u001b\u0085\u2028\u2029\u202e!").getText())
        .isEqualTo("hello Bryn !");
    assertThat(parse("WHISPER\tBryn\tHello").getTarget()).isEqualTo("Bryn");
    String letters = new String(Character.toChars(0x10400)).repeat(512);
    assertThat(parse("TELL Bryn " + letters).getText()).isEqualTo(letters);
    for (String prefix : List.of("SAY ", "WHISPER Bryn ", "TELL Bryn ")) {
      assertThatThrownBy(() -> parse(prefix + letters + "b"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("That's too long to say.");
    }
    assertThatThrownBy(() -> parse("SAY \u202e\u2028")).hasMessage("Say what?");
  }

  private String heard(String line) {
    return RegionalText.render(
        net.firedevops.firemud.gamesession.v1.RegionalLine.newBuilder()
            .setKind("SAY")
            .setObserver(true)
            .setActor("Ash")
            .setText(parse(line).getText())
            .build());
  }

  @Test
  void paddingCannotPushAFakeLineToTheLeftEdge() {
    var line = heard("SAY hi" + " ".repeat(68) + "Bryn drops a brass lamp.");
    assertThat(line).doesNotContain("    ");
  }

  @Test
  void aQuoteCannotEndTheSpeechAndStartAnotherSpeaker() {
    assertThat(heard("SAY hi.\" Bryn says, \"I quit")).doesNotContain("\" Bryn says, \"");
  }
}
