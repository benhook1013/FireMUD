package net.firedevops.firemud.gamelogic.combat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntSupplier;

/** The starting numbers, and a fight that remembers its state between ticks. */
final class FightTestSupport {
  static final FightRules RULES =
      new FightRules(20, 20, 2, 3, 5, 10, 2, 20, 3, 6, 15, 20, 2, 600, 3, 10);

  static final int STING = 0;
  static final int RAKE = 1;

  static final FightAction HIT = new FightAction.Hit();
  static final FightAction DRINK = new FightAction.Drink();
  static final FightAction BIND = new FightAction.Bind();
  static final FightAction STEP_BACK = new FightAction.StepBack();
  static final FightAction REST = new FightAction.Rest();
  static final FightAction PLANT = new FightAction.Plant("charm");
  static final FightAction PLANT_SECOND = new FightAction.Plant("second");

  static final Charm OPEN_THEN_HOLD =
      new Charm(List.of(new Mark(1, Mark.Kind.HOLD), new Mark(2, Mark.Kind.OPEN)));
  static final Charm HOLD_THEN_OPEN =
      new Charm(List.of(new Mark(1, Mark.Kind.OPEN), new Mark(2, Mark.Kind.HOLD)));

  private FightTestSupport() {}

  /** What happened on one tick. */
  record Entry(long tick, FightOutcome outcome, int playerHealth, int creatureHealth) {}

  /** A fight driven one call at a time. */
  static final class Fight {
    private final FightResolver resolver = new FightResolver(RULES);
    private final IntSupplier rolls;
    final List<Entry> log = new ArrayList<>();
    FightState state;

    Fight(IntSupplier rolls, Map<String, Charm> charms) {
      this.rolls = rolls;
      state = new FightState(PlayerState.fresh(RULES, 3, 3, charms), CreatureState.fresh(RULES));
    }

    /** A fight whose announcements follow this list, then repeat its last entry. */
    static Fight withStrikes(Map<String, Charm> charms, int... strikes) {
      int[] next = {0};
      return new Fight(() -> strikes[Math.min(next[0]++, strikes.length - 1)], charms);
    }

    List<FightOutcome> tick(long tick) {
      return tick(tick, null);
    }

    List<FightOutcome> tick(long tick, FightAction action) {
      // Only an announcement uses the roll, so a peek decides whether to spend one.
      Optional<FightAction> sent = Optional.ofNullable(action);
      boolean announces =
          resolver.resolve(state, tick, sent, STING).outcomes().stream()
              .anyMatch(FightOutcome.Announced.class::isInstance);
      FightStep step = resolver.resolve(state, tick, sent, announces ? rolls.getAsInt() : STING);
      state = step.state();
      for (FightOutcome outcome : step.outcomes()) {
        log.add(new Entry(tick, outcome, state.player().health(), creatureHealth(tick)));
      }
      return step.outcomes();
    }

    /** Resolves every tick from the first to the last, both included, with no action. */
    List<FightOutcome> ticks(long first, long last) {
      List<FightOutcome> outcomes = new ArrayList<>();
      for (long tick = first; tick <= last; tick++) {
        outcomes.addAll(tick(tick));
      }
      return outcomes;
    }

    int creatureHealth(long tick) {
      return state.creature().healthAt(RULES, tick);
    }
  }
}
