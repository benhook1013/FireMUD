package net.firedevops.firemud.gamelogic.combat;

import java.util.Objects;

/** One player and the creature in front of them. */
public record FightState(PlayerState player, CreatureState creature) {
  public FightState {
    Objects.requireNonNull(player, "player");
    Objects.requireNonNull(creature, "creature");
  }

  /** Whether these two are fighting. */
  public boolean fighting() {
    return creature.mode() == CreatureState.Mode.FIGHTING;
  }
}
