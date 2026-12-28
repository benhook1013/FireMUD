package net.firedevops.firemud.gamelogic.combat;

import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.BIND;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.DRINK;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.HIT;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.HOLD_THEN_OPEN;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.OPEN_THEN_HOLD;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.PLANT;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.RAKE;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.STING;
import static org.assertj.core.api.Assertions.assertThat;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import net.firedevops.firemud.gamelogic.combat.FightTestSupport.Fight;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Whole fights, played by simple players who only see what a real one would. Each runs with one
 * tick a second and with four, because the tick length must not change how a fight plays.
 */
class FightSimulationTest {
  /**
   * No fight here announces more than nine strikes, so these are all the fights there can be. Each
   * bit of a fight's number is one roll.
   */
  private static final int FIGHTS = 1 << 9;

  /** How someone plays: their action when they can next act, or null to wait. */
  private interface Player {
    FightAction choose(PlayerState self, Strike coming, boolean dulled, double seconds);
  }

  private static final Player CARELESS = (self, coming, dulled, seconds) -> dulled ? null : HIT;

  private static final Player CAREFUL =
      (self, coming, dulled, seconds) -> {
        if (dulled && self.vials() > 0) {
          return DRINK;
        }
        if (self.cut() && self.strips() > 0 && coming == Strike.RAKE) {
          return BIND;
        }
        return dulled ? null : HIT;
      };

  private static final Player WRONG_CURES =
      (self, coming, dulled, seconds) -> {
        if (dulled) {
          return BIND;
        }
        return self.cut() && coming == Strike.RAKE ? DRINK : HIT;
      };

  /** Careful, but plants their charm at the first chance after the opening hits. */
  private static final Player CAREFUL_WITH_CHARM =
      (self, coming, dulled, seconds) ->
          seconds > 5 && !self.charms().isEmpty() && !dulled
              ? PLANT
              : CAREFUL.choose(self, coming, dulled, seconds);

  private record Result(boolean won, int healthLeft, double seconds) {}

  private record Summary(int wins, double healthLeft, double seconds) {}

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void carelessFightMatchesTheWorkedExample(int ticksPerSecond) {
    assertThat(
            trace(ticksPerSecond, CARELESS, Map.of(), STING, RAKE, STING, RAKE, STING, RAKE, STING))
        .isEqualTo(
            "0 hit 20/18, 5 hit 20/16, 10 hit 20/14, 10 sting 18/14, 20 rake 15/14, "
                + "30 sting 13/14, 40 rake 7/14, 50 sting 5/14, 60 rake 1/14");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void carefulFightMatchesTheWorkedExample(int ticksPerSecond) {
    assertThat(
            trace(ticksPerSecond, CAREFUL, Map.of(), STING, RAKE, STING, RAKE, STING, RAKE, STING))
        .isEqualTo(
            "0 hit 20/18, 5 hit 20/16, 10 hit 20/14, 10 sting 18/14, 15 drink 18/14, "
                + "20 hit 18/12, 20 rake 15/12, 25 hit 15/10, 30 hit 15/8, 30 sting 13/8, "
                + "35 drink 13/8, 40 bind 13/8, 40 rake 10/8, 45 hit 10/6, 50 hit 10/4, "
                + "50 sting 8/4, 55 drink 8/4, 60 bind 8/4, 60 rake 5/4, 65 hit 5/2, 70 hit 5/0");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void rightCharmFightMatchesTheWorkedExample(int ticksPerSecond) {
    // The first sting is announced at 0 and cancelled at 10.
    assertThat(
            trace(
                ticksPerSecond,
                CAREFUL_WITH_CHARM,
                Map.of("charm", OPEN_THEN_HOLD),
                STING,
                STING,
                RAKE,
                STING))
        .isEqualTo(
            "0 hit 20/18, 5 hit 20/16, 10 plant 20/16, 15 hit 20/13, 20 hit 20/10, "
                + "25 hit 20/8, 30 hit 20/6, 35 hit 20/4, 35 sting 18/4, 40 drink 18/4, "
                + "45 hit 18/2, 45 rake 15/2, 50 hit 15/0");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void backwardsCharmFightMatchesTheWorkedExample(int ticksPerSecond) {
    assertThat(
            trace(
                ticksPerSecond,
                CAREFUL_WITH_CHARM,
                Map.of("charm", HOLD_THEN_OPEN),
                STING,
                RAKE,
                STING,
                RAKE,
                STING,
                RAKE,
                STING,
                RAKE))
        .isEqualTo(
            "0 hit 20/18, 5 hit 20/16, 10 plant 20/16, 10 sting 18/16, 15 drink 18/16, "
                + "20 hit 18/14, 20 rake 15/14, 25 hit 15/12, 30 hit 15/10, 30 sting 13/10, "
                + "35 drink 13/10, 40 bind 13/10, 40 rake 10/10, 45 hit 10/8, 50 hit 10/6, "
                + "50 sting 8/6, 55 drink 8/6, 60 bind 8/6, 60 rake 5/6, 65 hit 5/4, "
                + "70 hit 5/2, 70 sting 3/2, 75 bind 3/2, 80 rake 1/2");
  }

  @ParameterizedTest
  @CsvSource({"1, 0", "1, 3", "1, 5", "4, 0", "4, 3", "4, 5"})
  void preparationAndGoodAnswersDecideTheFight(int ticksPerSecond, int thinkingSeconds) {
    Summary careless = summary(ticksPerSecond, CARELESS, Map.of(), thinkingSeconds);
    Summary wrongCures = summary(ticksPerSecond, WRONG_CURES, Map.of(), thinkingSeconds);
    Summary careful = summary(ticksPerSecond, CAREFUL, Map.of(), thinkingSeconds);
    Summary backwards =
        summary(
            ticksPerSecond, CAREFUL_WITH_CHARM, Map.of("charm", HOLD_THEN_OPEN), thinkingSeconds);
    Summary rightCharm =
        summary(
            ticksPerSecond, CAREFUL_WITH_CHARM, Map.of("charm", OPEN_THEN_HOLD), thinkingSeconds);

    // The same share of wins as the rules' reference model: 0%, 0%, 80%, 44% and 100%.
    assertThat(careless.wins()).isZero();
    assertThat(wrongCures.wins()).isZero();
    assertThat(careful.wins()).isEqualTo(408);
    assertThat(backwards.wins()).isEqualTo(224);
    assertThat(rightCharm.wins()).isEqualTo(FIGHTS);

    assertThat(rightCharm.healthLeft()).isGreaterThan(careful.healthLeft() + 8);
    assertThat(careful.healthLeft()).isGreaterThan(backwards.healthLeft());
    assertThat(rightCharm.seconds()).isLessThan(careful.seconds());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void takingUpToFiveSecondsToAnswerChangesNothing(int ticksPerSecond) {
    for (int rolls = 0; rolls < FIGHTS; rolls++) {
      for (Player player : List.of(CARELESS, WRONG_CURES, CAREFUL)) {
        Result instant = play(ticksPerSecond, player, Map.of(), 0, rolls);
        assertSameEnding(play(ticksPerSecond, player, Map.of(), 3, rolls), instant);
        assertSameEnding(play(ticksPerSecond, player, Map.of(), 5, rolls), instant);
      }
      for (Charm charm : List.of(OPEN_THEN_HOLD, HOLD_THEN_OPEN)) {
        Map<String, Charm> charms = Map.of("charm", charm);
        Result instant = play(ticksPerSecond, CAREFUL_WITH_CHARM, charms, 0, rolls);
        assertSameEnding(play(ticksPerSecond, CAREFUL_WITH_CHARM, charms, 3, rolls), instant);
        assertSameEnding(play(ticksPerSecond, CAREFUL_WITH_CHARM, charms, 5, rolls), instant);
      }
    }
  }

  /** The length may differ by the odd tick, but not who won or what it cost. */
  private static void assertSameEnding(Result actual, Result expected) {
    assertThat(actual.won()).isEqualTo(expected.won());
    assertThat(actual.healthLeft()).isEqualTo(expected.healthLeft());
  }

  private static Summary summary(
      int ticksPerSecond, Player player, Map<String, Charm> charms, int thinkingSeconds) {
    List<Result> results = new ArrayList<>();
    for (int rolls = 0; rolls < FIGHTS; rolls++) {
      results.add(play(ticksPerSecond, player, charms, thinkingSeconds, rolls));
    }
    return new Summary(
        (int) results.stream().filter(Result::won).count(),
        results.stream().filter(Result::won).collect(Collectors.averagingInt(Result::healthLeft)),
        results.stream().collect(Collectors.averagingDouble(Result::seconds)));
  }

  private static Result play(
      int ticksPerSecond,
      Player player,
      Map<String, Charm> charms,
      int thinkingSeconds,
      int rolls) {
    int[] used = {0};
    Fight fight = new Fight(rules(ticksPerSecond), () -> nextRoll(rolls, used), charms);
    double seconds = run(fight, ticksPerSecond, player, thinkingSeconds);
    boolean won = fight.state.creature().mode() == CreatureState.Mode.BEATEN;
    return new Result(won, fight.state.player().health(), seconds);
  }

  private static int nextRoll(int rolls, int[] used) {
    assertThat(1 << used[0]).as("a fight used more rolls than are covered").isLessThan(FIGHTS);
    return (rolls >> used[0]++) & 1;
  }

  private static String trace(
      int ticksPerSecond, Player player, Map<String, Charm> charms, int... strikes) {
    Fight fight = Fight.withStrikes(rules(ticksPerSecond), charms, strikes);
    run(fight, ticksPerSecond, player, 1);
    return fight.log.stream()
        .filter(entry -> !name(entry.outcome()).isEmpty())
        .map(entry ->
            String.format(
                Locale.ROOT,
                "%s %s %d/%d",
                new DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT))
                    .format((double) entry.tick() / ticksPerSecond),
                name(entry.outcome()),
                // The log holds end-of-tick health, but a blow comes after the action.
                isStrike(entry.outcome())
                    ? entry.playerHealth()
                    : entry.playerHealth() + strikeDamage(fight, entry),
                entry.creatureHealth()))
        .collect(Collectors.joining(", "));
  }

  private static int strikeDamage(Fight fight, FightTestSupport.Entry action) {
    return fight.log.stream()
        .filter(entry -> entry.tick() == action.tick())
        .mapToInt(entry ->
            switch (entry.outcome()) {
              case FightOutcome.StingLanded sting -> sting.damage();
              case FightOutcome.RakeLanded rake -> rake.damage();
              default -> 0;
            })
        .sum();
  }

  private static boolean isStrike(FightOutcome outcome) {
    return outcome instanceof FightOutcome.StingLanded
        || outcome instanceof FightOutcome.RakeLanded;
  }

  /** The worked examples' word for an outcome, or nothing if they leave it out. */
  private static String name(FightOutcome outcome) {
    return switch (outcome) {
      case FightOutcome.Hit _ -> "hit";
      case FightOutcome.StingLanded _ -> "sting";
      case FightOutcome.RakeLanded _ -> "rake";
      case FightOutcome.Cured cured -> cure(cured.affliction());
      case FightOutcome.CuredNothing nothing -> cure(nothing.affliction());
      case FightOutcome.MarkActed acted -> acted.mark().kind() == Mark.Kind.OPEN ? "plant" : "";
      default -> "";
    };
  }

  private static String cure(Affliction affliction) {
    return affliction == Affliction.DULLED ? "drink" : "bind";
  }

  private static FightRules rules(int ticksPerSecond) {
    return FightTestSupport.rules(Duration.ofSeconds(1).dividedBy(ticksPerSecond));
  }

  /** Plays to the end and returns how many seconds it took. */
  private static double run(Fight fight, int ticksPerSecond, Player player, int thinkingSeconds) {
    long seenAt = 0;
    for (long tick = 0; tick < 1_000L * ticksPerSecond; tick++) {
      PlayerState self = fight.state.player();
      // Commands are planned while recovering, so only a new announcement costs thinking time.
      boolean ready =
          tick >= self.readyAt()
              && (tick == 0 || tick >= seenAt + (long) thinkingSeconds * ticksPerSecond);
      Strike coming = fight.state.creature().announced().map(AnnouncedStrike::strike).orElse(null);
      double seconds = (double) tick / ticksPerSecond;
      List<FightOutcome> outcomes =
          fight.tick(
              tick, ready ? player.choose(self, coming, self.dulledAt(tick), seconds) : null);
      if (outcomes.stream().anyMatch(FightOutcome.Announced.class::isInstance)) {
        seenAt = tick;
      }
      if (!fight.state.fighting()) {
        return seconds;
      }
    }
    throw new AssertionError("the fight never ended");
  }
}
