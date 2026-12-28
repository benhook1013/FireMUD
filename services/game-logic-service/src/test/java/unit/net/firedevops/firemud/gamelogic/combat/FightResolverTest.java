package net.firedevops.firemud.gamelogic.combat;

import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.BIND;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.DRINK;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.HIT;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.HOLD_THEN_OPEN;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.OPEN_THEN_HOLD;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.PLANT;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.PLANT_SECOND;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.RAKE;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.REST;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.RULES;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.STEP_BACK;
import static net.firedevops.firemud.gamelogic.combat.FightTestSupport.STING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import net.firedevops.firemud.gamelogic.combat.FightOutcome.MarkFailure;
import net.firedevops.firemud.gamelogic.combat.FightOutcome.Reason;
import net.firedevops.firemud.gamelogic.combat.FightTestSupport.Fight;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FightResolverTest {
  private static final Mark HIGH_OPEN = new Mark(2, Mark.Kind.OPEN);
  private static final Mark LOW_HOLD = new Mark(1, Mark.Kind.HOLD);
  private static final Mark HIGH_HOLD = new Mark(2, Mark.Kind.HOLD);
  private static final Mark LOW_OPEN = new Mark(1, Mark.Kind.OPEN);

  @Test
  void onlyTheFirstHitStartsTheFight() {
    Fight fight = Fight.withStrikes(Map.of("charm", OPEN_THEN_HOLD), STING);

    assertThat(fight.ticks(0, 30)).isEmpty();
    assertThat(fight.tick(31, PLANT)).containsExactly(refused(PLANT, Reason.NOT_FIGHTING));
    assertThat(fight.tick(32, STEP_BACK)).containsExactly(refused(STEP_BACK, Reason.NOT_FIGHTING));
    assertThat(fight.tick(33, HIT))
        .containsExactly(new FightOutcome.Hit(2, false), announced(Strike.STING, 43));
    assertThat(fight.state.player().charms()).containsKey("charm");
  }

  @Test
  void doingNothingAfterTheFirstHitLoses() {
    Fight fight = Fight.withStrikes(Map.of(), STING, RAKE, STING, RAKE, STING, RAKE);
    fight.tick(0, HIT);

    assertThat(fight.ticks(1, 200)).endsWith(new FightOutcome.Down());
    assertThat(fight.state.player().down()).isTrue();
    assertThat(fight.state.player().health()).isEqualTo(1);
    assertThat(fight.state.player().dulledAt(61)).isFalse();
    assertThat(fight.state.player().cut()).isFalse();
  }

  @Test
  void hittingTooSoonWaitsAndTheNewestCommandWins() {
    Fight fight = Fight.withStrikes(Map.of(), STING);
    fight.tick(0, HIT);

    assertThat(fight.tick(1, DRINK)).containsExactly(new FightOutcome.Waiting(DRINK));
    assertThat(fight.tick(2, HIT)).containsExactly(new FightOutcome.Waiting(HIT));
    assertThat(fight.ticks(3, 4)).isEmpty();
    assertThat(fight.tick(5)).containsExactly(new FightOutcome.Hit(2, false));
    assertThat(fight.state.player().waiting()).isEmpty();
    assertThat(fight.ticks(6, 9)).isEmpty();
  }

  @Test
  void aCommandSentAsTheWaitingOneFallsDueReplacesItUnlessRefused() {
    Fight replaced = Fight.withStrikes(Map.of(), STING);
    replaced.tick(0, HIT);
    replaced.tick(1, HIT);
    assertThat(replaced.tick(5, BIND))
        .containsExactly(new FightOutcome.CuredNothing(Affliction.CUT));

    Fight kept = Fight.withStrikes(Map.of(), STING);
    kept.tick(0, HIT);
    kept.tick(1, HIT);
    assertThat(kept.tick(5, REST))
        .containsExactly(refused(REST, Reason.FIGHTING), new FightOutcome.Hit(2, false));
  }

  @Test
  void aWaitingHitIsRefusedIfAStingLandsFirstAndCostsNoTime() {
    Fight fight = Fight.withStrikes(Map.of(), STING);
    fight.tick(0, HIT);
    fight.ticks(1, 7);
    fight.tick(8, BIND);
    assertThat(fight.tick(9, HIT)).containsExactly(new FightOutcome.Waiting(HIT));
    fight.ticks(10, 12);

    assertThat(fight.tick(13)).containsExactly(refused(HIT, Reason.DULLED));
    assertThat(fight.tick(14, HIT)).containsExactly(refused(HIT, Reason.DULLED));
    assertThat(fight.tick(14, DRINK)).containsExactly(new FightOutcome.Cured(Affliction.DULLED));
  }

  @Test
  void dulledBlocksHitAndPlantOnly() {
    Fight fight = Fight.withStrikes(Map.of("charm", OPEN_THEN_HOLD), RAKE, STING);
    fight.tick(0, HIT);
    fight.ticks(1, 20);

    assertThat(fight.tick(21, HIT)).containsExactly(refused(HIT, Reason.DULLED));
    assertThat(fight.tick(21, PLANT)).containsExactly(refused(PLANT, Reason.DULLED));
    assertThat(fight.tick(21, BIND)).containsExactly(new FightOutcome.Cured(Affliction.CUT));
    assertThat(fight.tick(26, DRINK)).containsExactly(new FightOutcome.Cured(Affliction.DULLED));

    Fight leaving = Fight.withStrikes(Map.of(), STING);
    leaving.tick(0, HIT);
    leaving.ticks(1, 10);
    assertThat(leaving.tick(11, STEP_BACK)).containsExactly(new FightOutcome.BrokeOff());
    assertThat(leaving.state.player().dulledAt(11)).isTrue();
  }

  @Test
  void dulledWearsOffAfterTwentyFullTicksAndASecondStingRestartsIt() {
    Fight fight = Fight.withStrikes(Map.of(), STING, STING);
    fight.tick(0, HIT);
    fight.ticks(1, 10);
    assertThat(fight.state.player().dulledAt(30)).isTrue();
    assertThat(fight.state.player().dulledAt(31)).isFalse();

    fight.ticks(11, 20);
    assertThat(fight.state.player().dulledAt(40)).isTrue();
    assertThat(fight.state.player().dulledAt(41)).isFalse();
  }

  @Test
  void curingNothingLosesTheTimeButKeepsTheSupply() {
    Fight fight = Fight.withStrikes(Map.of(), STING);

    assertThat(fight.tick(0, DRINK))
        .containsExactly(new FightOutcome.CuredNothing(Affliction.DULLED));
    assertThat(fight.tick(5, BIND)).containsExactly(new FightOutcome.CuredNothing(Affliction.CUT));
    assertThat(fight.state.player().vials()).isEqualTo(3);
    assertThat(fight.state.player().strips()).isEqualTo(3);
    assertThat(fight.state.player().readyAt()).isEqualTo(10);
  }

  @Test
  void curesAreRefusedWithoutSupplies() {
    Fight fight = Fight.withStrikes(Map.of(), STING);
    fight.state =
        new FightState(PlayerState.fresh(RULES, 0, 0, Map.of()), CreatureState.fresh(RULES));

    assertThat(fight.tick(0, DRINK)).containsExactly(refused(DRINK, Reason.NO_VIALS));
    assertThat(fight.tick(0, BIND)).containsExactly(refused(BIND, Reason.NO_STRIPS));
    assertThat(fight.state.player().readyAt()).isZero();
  }

  @Test
  void aRakeOnACutPlayerIsDeeperUntilItIsBound() {
    Fight fight = Fight.withStrikes(Map.of(), RAKE, RAKE, STING, RAKE);
    fight.tick(0, HIT);
    assertThat(fight.ticks(1, 10)).contains(new FightOutcome.RakeLanded(3, false));
    assertThat(fight.ticks(11, 20)).contains(new FightOutcome.RakeLanded(6, true));
    fight.ticks(21, 39);

    // Binding on the tick it lands still softens it.
    assertThat(fight.tick(40, BIND))
        .startsWith(new FightOutcome.Cured(Affliction.CUT), new FightOutcome.RakeLanded(3, false));
  }

  @Test
  void holdCancelsTheAnnouncedStrikeAndTheNextGetsItsFullWarning() {
    Fight fight = Fight.withStrikes(Map.of("charm", OPEN_THEN_HOLD), RAKE, STING);
    fight.tick(0, HIT);
    fight.ticks(1, 6);

    assertThat(fight.tick(7, PLANT))
        .containsExactly(
            new FightOutcome.MarkActed(HIGH_OPEN),
            new FightOutcome.MarkActed(LOW_HOLD),
            new FightOutcome.Held(22, Optional.of(Strike.RAKE)));
    assertThat(fight.state.player().charms()).isEmpty();
    assertThat(fight.ticks(8, 20)).isEmpty();
    assertThat(fight.tick(21, HIT)).containsExactly(new FightOutcome.Hit(3, true));
    assertThat(fight.tick(22))
        .containsExactly(new FightOutcome.Released(), announced(Strike.STING, 32));
    assertThat(fight.ticks(23, 31)).isEmpty();
    assertThat(fight.tick(32)).startsWith(new FightOutcome.StingLanded(2));
    assertThat(fight.tick(33, PLANT)).containsExactly(refused(PLANT, Reason.DULLED));
  }

  @Test
  void aSecondCharmPlantedAsTheFirstRunsOutKeepsTheCreatureHeld() {
    Fight fight =
        Fight.withStrikes(Map.of("charm", OPEN_THEN_HOLD, "second", OPEN_THEN_HOLD), STING);
    fight.tick(0, HIT);
    fight.tick(5, PLANT);
    fight.ticks(6, 19);

    assertThat(fight.tick(20, PLANT_SECOND))
        .startsWith(new FightOutcome.Released())
        .endsWith(new FightOutcome.Held(35, Optional.empty()));
    assertThat(fight.ticks(21, 34)).isEmpty();
  }

  @Test
  void twoBackwardsCharmsNeverHoldTheCreature() {
    Fight fight =
        Fight.withStrikes(Map.of("charm", HOLD_THEN_OPEN, "second", HOLD_THEN_OPEN), RAKE);
    fight.tick(0, HIT);

    for (FightAction plant : List.of(PLANT, PLANT_SECOND)) {
      long tick = fight.state.player().readyAt();
      assertThat(fight.tick(tick, plant))
          .startsWith(
              new FightOutcome.MarkDidNothing(HIGH_HOLD, MarkFailure.SHUTTER_SHUT),
              new FightOutcome.MarkActed(LOW_OPEN))
          .noneMatch(FightOutcome.Held.class::isInstance);
      assertThat(fight.state.creature().heldAt(tick)).isFalse();
    }
    assertThat(fight.tick(15, PLANT)).containsExactly(refused(PLANT, Reason.NO_CHARM));
  }

  @Test
  void aCharmNeedsDifferentNumbersOnItsMarks() {
    assertThatThrownBy(
            () -> new Charm(List.of(new Mark(1, Mark.Kind.OPEN), new Mark(1, Mark.Kind.HOLD))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Charm(List.of())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aLastHitOnTheTickOfAStrikeWins() {
    Fight fight = Fight.withStrikes(Map.of(), RAKE);
    fight.tick(0, HIT);
    CreatureState creature = fight.state.creature();
    fight.state =
        new FightState(
            fight.state.player(),
            new CreatureState(
                creature.mode(), 1, 0, 0, 0, creature.announced(), creature.recent()));

    assertThat(fight.tick(10, HIT))
        .containsExactly(new FightOutcome.Hit(2, false), new FightOutcome.Beaten());
    assertThat(fight.state.player().health()).isEqualTo(20);
    assertThat(fight.creatureHealth(10)).isZero();
    assertThat(fight.tick(609, HIT)).containsExactly(refused(HIT, Reason.CREATURE_BEATEN));
    assertThat(fight.creatureHealth(609)).isZero();
    assertThat(fight.creatureHealth(610)).isEqualTo(20);
    assertThat(fight.tick(610, HIT)).contains(new FightOutcome.Hit(2, false));
    assertThat(fight.creatureHealth(610)).isEqualTo(18);
  }

  @Test
  void steppingBackOnTheTickOfAStrikeEscapesAndClearsTheWaitingCommand() {
    Fight fight = Fight.withStrikes(Map.of(), RAKE);
    fight.tick(0, HIT);
    fight.tick(7, HIT);
    fight.tick(9, HIT);

    assertThat(fight.tick(10, STEP_BACK)).containsExactly(new FightOutcome.BrokeOff());
    assertThat(fight.state.player().health()).isEqualTo(20);
    assertThat(fight.state.player().waiting()).isEmpty();
    assertThat(fight.state.player().readyAt()).isEqualTo(12);
    assertThat(fight.ticks(11, 100)).isEmpty();
  }

  @Test
  void aCreatureLeftAloneRecoversAndStaysWaryForAWhile() {
    Fight fight = Fight.withStrikes(Map.of(), RAKE);
    fight.tick(0, HIT);
    fight.tick(5, HIT);
    fight.tick(6, STEP_BACK);

    assertThat(fight.creatureHealth(6)).isEqualTo(16);
    assertThat(fight.creatureHealth(9)).isEqualTo(17);
    assertThat(fight.creatureHealth(500)).isEqualTo(20);
    assertThat(fight.tick(25, HIT)).containsExactly(refused(HIT, Reason.CREATURE_WARY));
    assertThat(fight.tick(26, HIT)).contains(new FightOutcome.Hit(2, false));
  }

  @Test
  void dartingInAndOutNeverBeatsTheCreature() {
    Fight fight = Fight.withStrikes(Map.of(), STING, RAKE);
    long tick = 0;
    for (int visit = 0; visit < 200; visit++) {
      assertThat(fight.tick(tick, HIT)).contains(new FightOutcome.Hit(2, false));
      assertThat(fight.creatureHealth(tick)).isEqualTo(18);
      fight.tick(tick + 5, HIT);
      fight.tick(tick + 6, STEP_BACK);
      tick = fight.state.creature().drawableAt();
    }
    assertThat(fight.state.player().health()).isEqualTo(20);
  }

  @Test
  void aPlayerWhoLostCanOnlyRestUntilTheyHaveRecovered() {
    Fight fight = lostFight();
    PlayerState lost = fight.state.player();
    long tick = lost.readyAt() + 100;

    for (FightAction action : List.of(HIT, DRINK, BIND, PLANT, STEP_BACK)) {
      assertThat(fight.tick(tick, action)).containsExactly(refused(action, Reason.DOWN));
    }
    assertThat(fight.tick(tick, REST)).containsExactly(new FightOutcome.Resting());
    assertThat(fight.tick(tick + 26, HIT)).containsExactly(refused(HIT, Reason.DOWN));
    assertThat(fight.state.player().health()).isEqualTo(9);
    assertThat(fight.tick(tick + 27)).containsExactly(new FightOutcome.CanFightAgain());
    assertThat(fight.tick(tick + 28, HIT)).contains(new FightOutcome.Hit(2, false));
    assertThat(fight.state.player().health()).isEqualTo(10);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void fightAgainThresholdDoesNotInventRestOrWaiveRecovery(int threshold) {
    FightRules rules = rulesWithFightAgainHealth(threshold);
    Fight fight = Fight.withStrikes(rules, Map.of(), STING, RAKE, STING, RAKE, STING, RAKE);
    fight.tick(0, HIT);
    fight.ticks(1, 58);
    fight.tick(59, DRINK); // Still recovering when the final rake lands.
    assertThat(fight.tick(60)).endsWith(new FightOutcome.Down());
    assertThat(fight.state.player().down()).isTrue();
    assertThat(fight.state.player().health()).isOne();
    assertThat(fight.state.player().restedAt()).isEmpty();
    assertThat(fight.state.player().readyAt()).isEqualTo(64L);

    if (threshold == 1) {
      // The loss floor already meets the threshold. A later action may wait
      // for its ordinary recovery, but need not start a rest.
      assertThat(fight.tick(61, DRINK))
          .containsExactly(new FightOutcome.CanFightAgain(), new FightOutcome.Waiting(DRINK));
      assertThat(fight.state.player().down()).isFalse();
      assertThat(fight.state.player().restedAt()).isEmpty();
      assertThat(fight.state.player().health()).isOne();
      assertThat(fight.tick(63)).isEmpty();
      assertThat(fight.tick(64)).containsExactly(new FightOutcome.CuredNothing(Affliction.DULLED));
      assertThat(fight.state.player().readyAt()).isEqualTo(69L);
    } else {
      // One health is below the threshold. Waiting alone gains no health.
      assertThat(fight.tick(61, DRINK)).containsExactly(refused(DRINK, Reason.DOWN));
      assertThat(fight.tick(64, REST)).containsExactly(new FightOutcome.Resting());
      assertThat(fight.tick(66, HIT)).containsExactly(refused(HIT, Reason.DOWN));
      assertThat(fight.state.player().health()).isOne();
      assertThat(fight.tick(67)).containsExactly(new FightOutcome.CanFightAgain());
      assertThat(fight.state.player().health()).isEqualTo(2);
      assertThat(fight.state.player().readyAt()).isEqualTo(69L);
    }

    // Neither threshold changes the creature's existing wary deadline.
    assertThat(fight.tick(79, HIT)).containsExactly(refused(HIT, Reason.CREATURE_WARY));
    assertThat(fight.tick(80, HIT)).contains(new FightOutcome.Hit(2, false));
  }

  private static FightRules rulesWithFightAgainHealth(int threshold) {
    return new FightRules(
        RULES.playerMaxHealth(),
        RULES.creatureMaxHealth(),
        RULES.hitDamage(),
        RULES.heldHitDamage(),
        RULES.recovery(),
        RULES.warning(),
        RULES.stingDamage(),
        RULES.dulledFor(),
        RULES.rakeDamage(),
        RULES.rakeDamageWhenCut(),
        RULES.holdFor(),
        RULES.waryFor(),
        RULES.creatureTimePerHealth(),
        RULES.beatenFor(),
        RULES.restTimePerHealth(),
        threshold,
        RULES.tickLength());
  }

  @Test
  void restingAgainKeepsProgressAndActingEndsTheRest() {
    Fight fight = lostFight();
    long tick = 1_000;
    fight.tick(tick, REST);
    fight.tick(tick + 5, REST);
    fight.tick(tick + 6);
    assertThat(fight.state.player().health()).isEqualTo(3);

    fight.tick(tick + 60, DRINK);
    assertThat(fight.state.player().health()).isEqualTo(20);
    assertThat(fight.state.player().restedAt()).isEmpty();
  }

  @Test
  void aLateTickNeverShortensTheNextWarning() {
    Fight fight = Fight.withStrikes(Map.of(), RAKE, STING);
    fight.tick(0, HIT);

    assertThat(fight.tick(14))
        .containsExactly(new FightOutcome.RakeLanded(3, false), announced(Strike.STING, 24));
  }

  @Test
  void timesMustBeAPositiveWholeNumberOfTicks() {
    assertThatThrownBy(() -> FightTestSupport.rules(Duration.ofMillis(400)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("recovery");
    assertThatThrownBy(() -> FightTestSupport.rules(Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void recoveryOutsideAFightTakesTheSameTimeWithQuarterSecondTicks() {
    FightRules rules = FightTestSupport.rules(Duration.ofMillis(250));
    Fight fight = Fight.withStrikes(rules, Map.of(), RAKE);
    fight.tick(0, HIT);
    fight.ticks(1, 40);
    fight.tick(41, STEP_BACK);
    fight.tick(42, REST);

    assertThat(fight.state.player().health()).isEqualTo(17);
    assertThat(fight.creatureHealth(48)).isEqualTo(18);
    assertThat(fight.creatureHealth(49)).isEqualTo(19);
    fight.tick(53);
    assertThat(fight.state.player().health()).isEqualTo(17);
    fight.tick(54);
    assertThat(fight.state.player().health()).isEqualTo(18);
    assertThat(fight.tick(120, HIT)).containsExactly(refused(HIT, Reason.CREATURE_WARY));
    assertThat(fight.tick(121, HIT)).contains(new FightOutcome.Hit(2, false));
  }

  @ParameterizedTest
  @ValueSource(ints = {STING, RAKE, -1, Integer.MIN_VALUE, Integer.MAX_VALUE})
  void theSameRollNeverGivesThreeOfAStrikeRunning(int roll) {
    assertNoThreeRunning(
        new Random(0) {
          @Override
          public int nextInt() {
            return roll;
          }
        });
  }

  @Test
  void randomRollsNeverGiveThreeOfAStrikeRunning() {
    assertNoThreeRunning(new Random(7));
  }

  @Test
  void randomPlayKeepsHealthInRangeAndRepeatsExactly() {
    for (int seed = 0; seed < 300; seed++) {
      Fight first = randomFight(seed);
      Fight second = randomFight(seed);

      assertThat(first.log).isEqualTo(second.log);
      assertThat(first.state).isEqualTo(second.state);
      assertThat(first.log)
          .allMatch(entry -> entry.playerHealth() >= 1 && entry.playerHealth() <= 20)
          .allMatch(entry -> entry.creatureHealth() >= 0 && entry.creatureHealth() <= 20);
    }
  }

  @Test
  void resolvingDoesNotChangeItsInput() {
    FightResolver resolver = new FightResolver(RULES);
    FightState before =
        new FightState(
            PlayerState.fresh(RULES, 3, 3, Map.of("charm", OPEN_THEN_HOLD)),
            CreatureState.fresh(RULES));
    FightState fighting = resolver.resolve(before, 0, Optional.of(HIT), RAKE).state();

    FightStep once = resolver.resolve(fighting, 5, Optional.of(PLANT), STING);
    FightStep again = resolver.resolve(fighting, 5, Optional.of(PLANT), STING);

    assertThat(again).isEqualTo(once);
    assertThat(fighting.player().charms()).containsKey("charm");
    assertThat(before.creature()).isEqualTo(CreatureState.fresh(RULES));
  }

  private static void assertNoThreeRunning(Random rolls) {
    List<Strike> strikes = new ArrayList<>();
    for (int i = 0; i < 1_000; i++) {
      strikes.add(FightResolver.chooseStrike(strikes, rolls.nextInt()));
    }
    for (int i = 2; i < strikes.size(); i++) {
      assertThat(strikes.subList(i - 2, i + 1)).contains(Strike.STING, Strike.RAKE);
    }
  }

  private static Fight randomFight(int seed) {
    Random random = new Random(seed);
    Fight fight =
        new Fight(random::nextInt, Map.of("charm", OPEN_THEN_HOLD, "second", HOLD_THEN_OPEN));
    List<FightAction> actions =
        List.of(HIT, HIT, HIT, DRINK, BIND, PLANT, PLANT_SECOND, REST, STEP_BACK);
    for (long tick = 0; tick < 1_500; tick++) {
      boolean acts = random.nextInt(4) == 0;
      fight.tick(tick, acts ? actions.get(random.nextInt(actions.size())) : null);
    }
    return fight;
  }

  private static Fight lostFight() {
    Fight fight = Fight.withStrikes(Map.of(), STING, RAKE, STING, RAKE, STING, RAKE, STING);
    fight.tick(0, HIT);
    fight.ticks(1, 60);
    assertThat(fight.state.player().down()).isTrue();
    return fight;
  }

  private static FightOutcome refused(FightAction action, Reason reason) {
    return new FightOutcome.Refused(action, reason);
  }

  private static FightOutcome announced(Strike strike, long landsAt) {
    return new FightOutcome.Announced(strike, landsAt);
  }
}
