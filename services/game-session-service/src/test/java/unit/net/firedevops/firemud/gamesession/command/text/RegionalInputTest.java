package net.firedevops.firemud.gamesession.command.text;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.gamesession.text.RegionalText;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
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
  @CsvSource({
    "SAY hello, 1, SAY",
    "WHISPER Bryn hello, 2, WHISPER",
    "TELL Bryn hello, 3, TELL",
    "GET lamp, 4, GET",
    "DROP lamp, 5, DROP",
    "PUT lamp IN bag, 6, PUT",
    "TAKE lamp FROM bag, 7, TAKE",
    "WEAR cloak, 8, WEAR",
    "REMOVE cloak, 9, REMOVE"
  })
  void commandsKeepTheirWireNumbersAndPlainVerbs(String input, int number, String verb) {
    var action = parse(input);
    assertThat(action.getKindValue()).isEqualTo(number);
    assertThat(commandName(action.getKind())).isEqualTo(verb);
  }

  @Test
  void countsArticlesPrepositionsAndInventoryAliases() {
    var lamp = parse("GET a BrAss LaMp");
    assertThat(lamp.getKind()).isEqualTo(Kind.KIND_GET);
    assertThat(lamp.getItem()).isEqualTo("brass lamp");
    assertThat(lamp.hasQuantity()).isFalse();
    assertThat(parse("TAKE the brass lamp")).isEqualTo(lamp);
    var transfer = parse("PUT my lamp IN a canvas bag");
    assertThat(transfer).isEqualTo(parse("put an lamp into the canvas bag"));
    assertThat(transfer.getContainer()).isEqualTo("canvas bag");
    assertThat(transfer.getItem()).isEqualTo("lamp");
    // The first separator splits the line. The container's own name may hold the other one.
    for (String separator : List.of("in", "into"))
      for (String container : List.of("bag in blue", "bag into blue")) {
        var put = parse("PUT lamp " + separator + " " + container);
        assertThat(put.getItem()).isEqualTo("lamp");
        assertThat(put.getContainer()).isEqualTo(container);
      }
    var take = parse("take 3 copper coins from my bag");
    assertThat(take.getKind()).isEqualTo(Kind.KIND_TAKE);
    assertThat(take.getQuantity()).isEqualTo(3);
    assertThat(take.getItem()).isEqualTo("copper coins");
    assertThat(parse("DROP coins").hasQuantity()).isFalse();
    assertThat(parse("DROP 1 coins").getQuantity()).isOne();
    assertThat(parse("wear the cloak").getKind()).isEqualTo(Kind.KIND_WEAR);
    assertThat(parse("REMOVE cloak").getKind()).isEqualTo(Kind.KIND_REMOVE);
    for (String alias : List.of("inventory", "INV", "i"))
      assertThat(parser.parse(alias).type()).isEqualTo(TextCommandType.INVENTORY);
    for (String command : List.of("CREATE lamp", "AFK", "LOOK", "INV"))
      assertThatThrownBy(() -> parse(command)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @CsvSource({
    "TAKE from FROM bag, from",
    "TAKE 1 from FROM bag, from",
    "PUT in INTO bag, in",
    "PUT into IN bag, into",
    "PUT 1 in IN bag, in"
  })
  void containerSeparatorsCanBeItemNames(String line, String item) {
    var action = parse(line);
    assertThat(action.getItem()).isEqualTo(item);
    assertThat(action.getContainer()).isEqualTo("bag");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "SAY|Say what?",
        "WHISPER Bryn|Whisper what to whom?",
        "TELL|Tell whom what?",
        "GET|You don't see that here.",
        "PUT lamp IN|You don't see that here.",
        "DROP 0 coins|There aren't that many.",
        "GET -1 lamp|There aren't that many.",
        "PUT 2147483648 lamps INTO bag|There aren't that many.",
        "WEAR 3 cloaks|There aren't that many.",
        "take from bag|That isn't in there."
      })
  void badInputReturnsOnlyFixedPlayerText(String line, String refusal) {
    assertThatThrownBy(() -> parse(line))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(refusal)
        .hasNoCause();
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
