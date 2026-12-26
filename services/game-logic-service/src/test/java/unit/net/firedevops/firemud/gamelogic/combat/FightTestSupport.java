package net.firedevops.firemud.gamelogic.combat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntSupplier;

/** The starting numbers, and a fight that remembers its state between ticks. */
final class FightTestSupport {
  /** The starting numbers with one-second ticks, so a tick in a test reads as a second. */
  static final FightRules RULES = rules(Duration.ofSeconds(1));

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

  /** The starting numbers, for an engine with this tick length. */
  static FightRules rules(Duration tickLength) {
    return new FightRules(
        20,
        20,
        2,
        3,
        Duration.ofSeconds(5),
        Duration.ofSeconds(10),
        2,
        Duration.ofSeconds(20),
        3,
        6,
        Duration.ofSeconds(15),
        Duration.ofSeconds(20),
        Duration.ofSeconds(2),
        Duration.ofSeconds(600),
        Duration.ofSeconds(3),
        10,
        tickLength);
  }

  /** What happened on one tick. */
  record Entry(long tick, FightOutcome outcome, int playerHealth, int creatureHealth) {}

  /** A fight driven one call at a time. */
  static final class Fight {
    private final FightRules rules;
    private final FightResolver resolver;
    private final IntSupplier rolls;
    final List<Entry> log = new ArrayList<>();
    FightState state;

    Fight(IntSupplier rolls, Map<String, Charm> charms) {
      this(RULES, rolls, charms);
    }

    Fight(FightRules rules, IntSupplier rolls, Map<String, Charm> charms) {
      this.rules = rules;
      this.resolver = new FightResolver(rules);
      this.rolls = rolls;
      state = new FightState(PlayerState.fresh(rules, 3, 3, charms), CreatureState.fresh(rules));
    }

    /** A fight whose announcements follow this list, then repeat its last entry. */
    static Fight withStrikes(Map<String, Charm> charms, int... strikes) {
      return withStrikes(RULES, charms, strikes);
    }

    static Fight withStrikes(FightRules rules, Map<String, Charm> charms, int... strikes) {
      int[] next = {0};
      return new Fight(rules, () -> strikes[Math.min(next[0]++, strikes.length - 1)], charms);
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
      return state.creature().healthAt(rules, tick);
    }
  }
}
