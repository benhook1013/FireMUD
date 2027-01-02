package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.Database;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * Three players talk, race for one lamp and share a heap of coins in the launched world. All three
 * start in its first room, where the launch put a lamp, ten coins, a bag and a cloak.
 */
final class OrdinaryFirstWalkThings {
  /** What the players say. No log of any service may hold one of these words. */
  static final Pattern SPOKEN = Pattern.compile("(?i)quince|bramble|thistle|marrow");

  private static final String LAMP = "a brass lamp";
  private static final int RACES = 20;
  private static final Pattern COINS = Pattern.compile("(\\d+|a) copper coin");

  private final OrdinaryFirstWalkPlayer ash;
  private final OrdinaryFirstWalkPlayer bryn;
  private final OrdinaryFirstWalkPlayer cyd;
  private final List<OrdinaryFirstWalkPlayer> everyone;
  private final Database world;
  private final DSLContext gameSession;

  OrdinaryFirstWalkThings(
      OrdinaryFirstWalkPlayer ash,
      OrdinaryFirstWalkPlayer bryn,
      OrdinaryFirstWalkPlayer cyd,
      Database world,
      DSLContext gameSession) {
    this.world = world;
    this.gameSession = gameSession;
    this.ash = ash;
    this.bryn = bryn;
    this.cyd = cyd;
    everyone = List.of(ash, bryn, cyd);
  }

  /** How many of each thing the world holds, wherever they are. */
  static void requireNothingLostOrMade(DSLContext entity) {
    assertThat(
            entity
                .fetch(
                    """
                    SELECT k.name, sum(i.quantity) AS total FROM entity_item i
                    JOIN entity_item_kind k ON k.tenant_id = i.tenant_id
                      AND k.kind_id = i.kind_id AND k.game_version_id = i.kind_version_id
                    GROUP BY k.name
                    """)
                .intoMap(row -> row.get(0, String.class), row -> row.get(1, Integer.class)))
        .isEqualTo(Map.of(LAMP, 1, "a copper coin", 10, "a canvas bag", 1, "a wool cloak", 1));
  }

  void walk() throws Exception {
    seeEachOther();
    talk();
    goAway();
    raceForTheLamp();
    shareTheCoins();
    useTheBagAndTheCloak();
    loseWhatFollowsAFailedStep();
  }

  private void seeEachOther() throws Exception {
    for (var player : everyone) {
      var others = everyone.stream().filter(other -> other != player).map(p -> p.name).toList();
      assertThat(player.look())
          .contains("Room: Selected start", "On the ground: ")
          .contains(LAMP, "10 copper coins", "a canvas bag", "a wool cloak")
          .containsPattern(
              others.get(0)
                  + " and "
                  + others.get(1)
                  + " are here\\.|"
                  + others.get(1)
                  + " and "
                  + others.get(0)
                  + " are here\\.")
          .doesNotContain(player.name);
    }
    does(ash, "MOVE EAST", "You move east.", "Ash leaves east.", bryn, cyd);
    assertThat(ash.look())
        .contains("Room: Selected destination")
        .doesNotContain(" here.", "On the ground");
    does(ash, "MOVE WEST", "You move west.", "Ash arrives from the east.", bryn, cyd);
    settled();
  }

  private void talk() throws Exception {
    does(ash, "SAY quince", "You say, \"Quince.\"", "Ash says, \"Quince.\"", bryn, cyd);
    does(bryn, "SAY quince", "You say, \"Quince.\"", "Bryn says, \"Quince.\"", ash, cyd);
    does(bryn, "MOVE EAST", "You move east.", "Bryn leaves east.", ash, cyd);
    // Words typed behind a step are heard where the step ends, and words before one where it began.
    ash.type("MOVE EAST", "SAY quince");
    ash.reads("You move east.", "You say, \"Quince.\"");
    bryn.reads("Ash arrives from the west.", "Ash says, \"Quince.\"");
    cyd.reads("Ash leaves east.");
    ash.type("SAY bramble", "MOVE WEST");
    ash.reads("You say, \"Bramble.\"", "You move west.");
    bryn.reads("Ash says, \"Bramble.\"", "Ash leaves west.");
    cyd.reads("Ash arrives from the east.");
    does(bryn, "MOVE WEST", "You move west.", "Bryn arrives from the east.", ash, cyd);
    settled();

    does(
        ash,
        "WHISPER Bryn quince",
        "You whisper to Bryn, \"Quince.\"",
        "Ash whispers to you, \"Quince.\"",
        bryn);
    refuses(ash, "WHISPER Nobody quince", "There is nobody here called that.");
    refuses(ash, "WHISPER Ash quince", "You mutter to yourself.");
    refuses(ash, "SAY", "Say what?");
    does(cyd, "MOVE EAST", "You move east.", "Cyd leaves east.", ash, bryn);
    does(cyd, "TELL Bryn quince", "You tell Bryn, \"Quince.\"", "Cyd tells you, \"Quince.\"", bryn);
    refuses(cyd, "TELL Nobody quince", "Nobody called that is here in the world right now.");
    settled();
  }

  private void goAway() throws Exception {
    does(bryn, "AFK", "You are marked as away.", "");
    assertThat(ash.look()).contains("Bryn (away) is here.");
    does(
        ash,
        "WHISPER Bryn quince",
        "You whisper to Bryn, \"Quince.\" Bryn is away.",
        "Ash whispers to you, \"Quince.\"",
        bryn);
    bryn.look();
    assertThat(ash.look()).contains("Bryn is here.");
    does(bryn, "AFK", "You are marked as away.", "");
    does(bryn, "AFK OFF", "You are no longer marked as away.", "");
    does(cyd, "MOVE WEST", "You move west.", "Cyd arrives from the east.", ash, bryn);
    settled();
  }

  private void raceForTheLamp() throws Exception {
    for (int race = 0; race < RACES; race++) {
      ash.type("GET LAMP");
      bryn.type("GET LAMP");
      boolean ashWon = won(ash);
      assertThat(won(bryn)).as("race %s", race).isNotEqualTo(ashWon);
      var winner = ashWon ? ash : bryn;
      var loser = ashWon ? bryn : ash;
      for (var other : List.of(loser, cyd)) other.reads(winner.name + " picks up a brass lamp.");
      drops(winner, "LAMP", LAMP, loser, cyd);
    }
    settled();
  }

  private static boolean won(OrdinaryFirstWalkPlayer player) throws Exception {
    return player
        .read(
            line ->
                line.equals("You pick up a brass lamp.")
                    || line.equals("ERROR ITEM_CHANGED Someone else got to it first.")
                    || line.equals("ERROR MISSING_HERE You don't see that here."),
            "the lamp or a refusal",
            10)
        .startsWith("You");
  }

  private void shareTheCoins() throws Exception {
    ash.type("GET 3 COINS");
    bryn.type("GET 3 COINS");
    ash.reads("You pick up 3 copper coins.");
    bryn.reads("You pick up 3 copper coins.");
    ash.reads("Bryn picks up 3 copper coins.");
    bryn.reads("Ash picks up 3 copper coins.");
    for (var actor : List.of(ash, bryn)) cyd.reads(actor.name + " picks up 3 copper coins.");
    assertThat(cyd.look()).contains("4 copper coins");
    assertThat(ash.inventory()).contains("You are carrying 3 copper coins.");
    refuses(ash, "GET 9 COINS", "There aren't that many.");
    drops(ash, "COIN", "a copper coin", bryn, cyd);
    does(
        ash, "GET COINS", "You pick up 5 copper coins.", "Ash picks up 5 copper coins.", bryn, cyd);
    ash.type("DROP COINS", "INVENTORY");
    ash.reads("You drop 7 copper coins.");
    assertThat(ash.readsPart("You are carrying ")).contains("You are carrying nothing.");
    for (var other : List.of(bryn, cyd)) other.reads("Ash drops 7 copper coins.");
    drops(bryn, "COINS", "3 copper coins", ash, cyd);
    assertThat(cyd.look()).contains("10 copper coins");
    settled();
  }

  private void useTheBagAndTheCloak() throws Exception {
    picksUp(ash, "LAMP", LAMP, bryn, cyd);
    does(
        ash,
        "PUT LAMP IN BAG",
        "You put a brass lamp in a canvas bag.",
        "Ash puts a brass lamp in a canvas bag.",
        bryn,
        cyd);
    refuses(ash, "PUT BAG IN BAG", "You aren't carrying that.");
    picksUp(bryn, "BAG", "a canvas bag", ash, cyd);
    assertThat(bryn.inventory()).contains("You are carrying a canvas bag.").doesNotContain("lamp");
    refuses(ash, "TAKE LAMP FROM BAG", "You don't see that here.");
    drops(bryn, "BAG", "a canvas bag", ash, cyd);
    does(
        ash,
        "TAKE LAMP FROM BAG",
        "You take a brass lamp from a canvas bag.",
        "Ash takes a brass lamp from a canvas bag.",
        bryn,
        cyd);
    refuses(ash, "TAKE LAMP FROM BAG", "That isn't in there.");
    drops(ash, "LAMP", LAMP, bryn, cyd);
    picksUp(ash, "CLOAK", "a wool cloak", bryn, cyd);
    does(ash, "WEAR CLOAK", "You put on a wool cloak.", "Ash puts on a wool cloak.", bryn, cyd);
    assertThat(ash.inventory())
        .contains("You are carrying nothing.\nYou are wearing a wool cloak.");
    refuses(ash, "DROP CLOAK", "Take it off first.");
    does(
        ash,
        "REMOVE CLOAK",
        "You take off a wool cloak.",
        "Ash takes off a wool cloak.",
        bryn,
        cyd);
    drops(ash, "CLOAK", "a wool cloak", bryn, cyd);
    picksUp(ash, "LAMP", LAMP, bryn, cyd);
    refuses(ash, "WEAR LAMP", "You can't wear that.");
    drops(ash, "LAMP", LAMP, bryn, cyd);
    settled();
  }

  private void loseWhatFollowsAFailedStep() throws Exception {
    world
        .write()
        .executeWithoutResult(status -> {
          // No step can be tried while World can't read its exits, so the words are always queued
          // behind a step that hasn't failed yet.
          world.dsl().execute("LOCK TABLE room_instance_exit IN ACCESS EXCLUSIVE MODE");
          try {
            ash.type("MOVE NORTH", "SAY thistle");
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (gameSession.fetchCount(DSL.table("gs_region_command")) < 2) {
              assertThat(System.nanoTime()).as("Both commands are queued").isLessThan(end);
              TimeUnit.MILLISECONDS.sleep(10);
            }
          } catch (Exception failure) {
            throw new IllegalStateException(failure);
          }
        });
    ash.readsPart("ERROR MOVE_NOT_APPLIED");
    assertThat(ash.readsPart("ERROR LOST_BEFORE"))
        .endsWith("You didn't do that, because an earlier step failed.");
    settled();
  }

  /** Two players keep taking and dropping coins while {@code interruption} runs. */
  void whileCoinsMove(Callable<?> interruption) throws Exception {
    var stop = new AtomicBoolean();
    try (var hands = Executors.newVirtualThreadPerTaskExecutor()) {
      var moving =
          List.of(ash, bryn).stream()
              .map(player -> hands.submit(() -> juggle(player, stop)))
              .toList();
      try {
        TimeUnit.SECONDS.sleep(5);
        interruption.call();
      } finally {
        stop.set(true);
      }
      for (var player : moving) assertThat(player.get()).as("coins moved").isPositive();
    }
  }

  /** Every command gets one answer, unless the connection ends. */
  private static int juggle(OrdinaryFirstWalkPlayer player, AtomicBoolean stop) throws Exception {
    int moved = 0;
    for (int turn = 0; !stop.get(); turn++) {
      boolean taking = turn % 2 == 0;
      String answer;
      try {
        player.type(taking ? "GET COIN" : "DROP COIN");
        answer = player.read(OrdinaryFirstWalkPlayer::answer, "one answer", 60);
      } catch (EOFException closed) {
        return moved;
      } catch (CompletionException failure) {
        if (failure.getCause() instanceof IOException && player.isDisconnected()) return moved;
        throw failure;
      }
      if (answer.startsWith("You ")) {
        assertThat(answer)
            .isEqualTo(taking ? "You pick up a copper coin." : "You drop a copper coin.");
        moved++;
      } else {
        assertThat(answer)
            .matches(
                "ERROR .* (You can't do that right now|That may not have happened\\. Check before you"
                    + " try again|Someone else got to it first|You aren't carrying that|You don't"
                    + " see that here)\\.");
      }
    }
    player.noMoreAnswers();
    return moved;
  }

  /** With no sealed item work, an outage can refuse GET without stopping anyone's speech. */
  void refuseUnsealedItem() throws Exception {
    ash.type("GET LAMP", "SAY bramble");
    does(bryn, "SAY quince", "You say, \"Quince.\"", "Bryn says, \"Quince.\"", ash, cyd);
    ash.reads("ERROR ITEM_UNAVAILABLE You can't do that right now.", "You say, \"Bramble.\"");
    for (var other : List.of(bryn, cyd)) other.reads("Ash says, \"Bramble.\"");
    // The connection may have had its three-second progress reminder.
    ash.forget();
    bryn.nothingMore();
    cyd.nothingMore();
  }

  /** What Cyd types while Entity is away gets an answer each, whichever it is. */
  void typeWhileEntityIsAway() throws Exception {
    cyd.type("SAY marrow", "MOVE EAST");
  }

  void entityIsBack() throws Exception {
    cyd.read(line -> line.equals("You say, \"Marrow.\"") || line.startsWith("ERROR "), "words", 60);
    cyd.read(line -> line.equals("You move east.") || line.startsWith("ERROR "), "a step", 60);
    long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    for (String answer = ""; !answer.startsWith("You "); ) {
      assertThat(System.nanoTime()).as("Still refused: %s", answer).isLessThan(end);
      TimeUnit.SECONDS.sleep(1);
      ash.type("GET LAMP");
      answer =
          ash.read(
              line -> line.equals("You pick up a brass lamp.") || line.startsWith("ERROR "),
              "the lamp",
              60);
    }
    ash.type("DROP LAMP");
    ash.reads("You drop a brass lamp.");
    // LOOK reaches Entity over Game Logic's own connection, which may come back later.
    String seen = "";
    while (!seen.contains("Room: ")) {
      assertThat(System.nanoTime()).as("Still refused: %s", seen).isLessThan(end);
      if (!seen.isEmpty()) TimeUnit.SECONDS.sleep(1);
      cyd.type("LOOK");
      seen = cyd.read(line -> line.contains("Room: ") || line.startsWith("ERROR "), "the room", 60);
    }
    if (seen.contains("Room: Selected destination")) {
      cyd.type("MOVE WEST");
      cyd.reads("You move west.");
    }
    for (var player : everyone) player.look();
    for (var player : everyone) player.noMoreAnswers();
    for (var player : everyone) player.forget();
  }

  void enterAgain() throws Exception {
    for (var player : everyone) {
      if (player != cyd) player.noMoreAnswers();
      player.close();
      player.enter();
    }
    TimeUnit.SECONDS.sleep(2);
    for (var player : everyone) player.nothingMore();
  }

  void countTheCoins() throws Exception {
    var ground = cyd.look();
    assertThat(coins(ash.inventory()) + coins(bryn.inventory()) + coins(ground)).isEqualTo(10);
    assertThat(ground).contains(LAMP, "a canvas bag", "a wool cloak");
  }

  private static int coins(String text) {
    var found = COINS.matcher(text);
    if (!found.find()) return 0;
    return found.group(1).equals("a") ? 1 : Integer.parseInt(found.group(1));
  }

  /**
   * Someone who still plays can't come in a second time, and doesn't notice the attempt. Once the
   * first connection has gone, the second one takes the place.
   */
  void playFromAnotherConnection(OrdinaryFirstWalkPlayer ashAgain) throws Exception {
    ashAgain.refused();
    bryn.type("SAY quince");
    bryn.reads("You say, \"Quince.\"");
    for (var hearer : List.of(ash, cyd)) hearer.reads("Bryn says, \"Quince.\"");
    ash.look();
    ash.close();
    ashAgain.enter();
    for (var player : List.of(bryn, cyd)) player.forget();
    bryn.type("SAY quince");
    bryn.reads("You say, \"Quince.\"");
    for (var hearer : List.of(ashAgain, cyd)) hearer.reads("Bryn says, \"Quince.\"");
  }

  private static void picksUp(
      OrdinaryFirstWalkPlayer actor, String word, String thing, OrdinaryFirstWalkPlayer... others)
      throws Exception {
    does(
        actor,
        "GET " + word,
        "You pick up " + thing + ".",
        actor.name + " picks up " + thing + ".",
        others);
  }

  private static void drops(
      OrdinaryFirstWalkPlayer actor, String word, String thing, OrdinaryFirstWalkPlayer... others)
      throws Exception {
    does(
        actor,
        "DROP " + word,
        "You drop " + thing + ".",
        actor.name + " drops " + thing + ".",
        others);
  }

  private static void does(
      OrdinaryFirstWalkPlayer actor,
      String command,
      String answer,
      String heard,
      OrdinaryFirstWalkPlayer... others)
      throws Exception {
    actor.type(command);
    actor.reads(answer);
    for (var other : others) other.reads(heard);
  }

  private static void refuses(OrdinaryFirstWalkPlayer actor, String command, String text)
      throws Exception {
    actor.type(command);
    assertThat(actor.readsPart(text)).startsWith("ERROR ");
  }

  /** A line that went to the wrong player has arrived before this answer. */
  private void settled() throws Exception {
    for (var player : everyone) player.look();
    for (var player : everyone) player.nothingMore();
  }
}
