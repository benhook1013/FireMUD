package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.gamesession.text.RegionalText.render;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse;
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
        "GET|You pick up a brass lamp.|Ash picks up a brass lamp.",
        "DROP|You drop 3 copper coins.|Ash drops 3 copper coins.",
        "PUT|You put a brass lamp in a canvas bag.|Ash puts a brass lamp in a canvas bag.",
        "TAKE|You take a brass lamp from a canvas bag.|Ash takes a brass lamp from a canvas bag.",
        "WEAR|You put on a wool cloak.|Ash puts on a wool cloak.",
        "REMOVE|You take off a wool cloak.|Ash takes off a wool cloak."
      })
  void eachCommandHasSeparatePersonalAndObserverWording(String kind, String own, String other) {
    var line =
        RegionalLine.newBuilder()
            .setKind(kind)
            .setActor("Ash")
            .setTarget("Bryn")
            .setText("hello")
            .setContainer("a canvas bag")
            .setItem(
                switch (kind) {
                  case "WEAR", "REMOVE" -> "a wool cloak";
                  case "DROP" -> "a copper coin";
                  default -> "a brass lamp";
                })
            .setQuantity(kind.equals("DROP") ? 3 : 1)
            .setPlural("copper coins");
    assertThat(render(line.build())).isEqualTo(own);
    if (kind.equals("WHISPER") || kind.equals("TELL"))
      assertThat(render(line.setAway(true).build())).isEqualTo(own + " Bryn is away.");
    assertThat(render(line.setObserver(true).build())).isEqualTo(other);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "MISSING_HERE|You don't see that here.",
        "NOT_CARRIED|You aren't carrying that.",
        "NOT_WORN|You aren't wearing that.",
        "NOT_INSIDE|That isn't in there.",
        "AMBIGUOUS|Which do you mean: a brass lamp or a tin lamp?",
        "NOT_PORTABLE|That isn't something you can take.",
        "NOT_ENOUGH|There aren't that many.",
        "ITEM_CHANGED|Someone else got to it first.",
        "NOT_CONTAINER|You can't put things in that.",
        "NOT_WEARABLE|You can't wear that.",
        "SLOT_TAKEN|You're already wearing something there.",
        "WORN|Take it off first.",
        "CARRY_FULL|You can't carry any more.",
        "GROUND_FULL|There's no room to put that down here.",
        "CONTAINER_FULL|It's full.",
        "NO_LOCAL_PERSON|There is nobody here called that.",
        "NO_WORLD_PERSON|Nobody called that is here in the world right now.",
        "MUTTER|You mutter to yourself.",
        "TOO_MANY_LISTENERS|There are too many people here to be heard.",
        "NEVER|That may not have happened. Check before you try again.",
        "LOST_BEFORE_STAGING|You didn't do that, because an earlier step failed.",
        "ITEMS_UNREADABLE|You can't do that right now.",
        "OUT_OF_USE|You can't use that any more.",
        "ITEM_UNAVAILABLE|You can't do that right now."
      })
  void onlyTheActorSeesRefusals(String code, String expected) {
    var line =
        RegionalLine.newBuilder()
            .setKind("TELL")
            .setReason(code)
            .addChoices("a brass lamp")
            .addChoices("a tin lamp")
            .setText("hello");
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
  void personalNoticesAndInventory() {
    assertThat(render(RegionalLine.newBuilder().setKind("AFK_ON").build()))
        .isEqualTo("You are marked as away.");
    assertThat(render(RegionalLine.newBuilder().setKind("AFK_OFF").build()))
        .isEqualTo("You are no longer marked as away.");
    assertThat(render(RegionalLine.newBuilder().setKind("MISSED").build()))
        .isEqualTo("You missed some of what happened.");
    var inventory = ResolveInventoryResponse.newBuilder();
    assertThat(RegionalText.inventory(inventory.build())).isEqualTo("You are carrying nothing.");
    var item = ItemFact.newBuilder().setHolder(ItemFact.Holder.HOLDER_CARRIED).setQuantity(1);
    inventory.addItems(item.setKind(ItemKind.newBuilder().setName("a brass lamp")));
    inventory.addItems(
        item.setQuantity(12).setKind(ItemKind.newBuilder().setPlural("copper coins")));
    inventory.addItems(
        item.setQuantity(1)
            .setWornWhere("body")
            .setKind(ItemKind.newBuilder().setName("a wool cloak")));
    assertThat(RegionalText.inventory(inventory.build()))
        .isEqualTo(
            "You are carrying a brass lamp and 12 copper coins.\nYou are wearing a wool cloak.");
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
