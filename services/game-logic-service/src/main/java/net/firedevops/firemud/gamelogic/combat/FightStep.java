package net.firedevops.firemud.gamelogic.combat;

import java.util.List;
import java.util.Objects;

/** The result of one tick: the new state, and what happened in the order it happened. */
public record FightStep(FightState state, List<FightOutcome> outcomes) {
  public FightStep {
    Objects.requireNonNull(state, "state");
    outcomes = List.copyOf(outcomes);
  }
}
