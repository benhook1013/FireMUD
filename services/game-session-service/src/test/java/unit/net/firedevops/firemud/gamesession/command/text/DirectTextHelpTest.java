package net.firedevops.firemud.gamesession.command.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class DirectTextHelpTest {
  @Test
  void distinguishesLoginSyntaxInTheListAndTopic() {
    String list = DirectTextHelp.list(DirectTextHelp.Place.SIGNED_OUT, Map.of());
    String topic = DirectTextHelp.read("LOGIN", Map.of()).orElseThrow();
    for (String help : new String[] {list, topic}) {
      assertTrue(help.contains("LOGIN (browser)"));
      assertTrue(help.contains("LOGIN <email> <password> (Telnet)"));
      assertTrue(help.contains("In the browser, use LOGIN without arguments."));
    }
    assertFalse(
        DirectTextHelp.list(DirectTextHelp.Place.LOBBY, Map.of()).contains("LOGIN (browser)"));
    assertFalse(
        DirectTextHelp.list(DirectTextHelp.Place.WORLD, Map.of()).contains("LOGIN (browser)"));
  }

  @Test
  void listsTheCloseCommandInEveryPlaceAndRecognizesQuitAsAnAlias() {
    for (DirectTextHelp.Place place : DirectTextHelp.Place.values()) {
      assertTrue(
          DirectTextHelp.list(place, Map.of())
              .contains("- LOGOUT: Leave and close the connection."));
    }
    assertEquals(DirectTextHelp.read("LOGOUT", Map.of()), DirectTextHelp.read("QUIT", Map.of()));
    assertTrue(DirectTextHelp.read("QUIT", Map.of()).isPresent());
  }
}
