package net.firedevops.firemud.gamelogic.combat;

import java.util.Objects;

/** Something the player tries to do. */
public sealed interface FightAction {

  /** Strike the creature. The first hit starts the fight. */
  record Hit() implements FightAction {}

  /** Drink a vial to cure being dulled. */
  record Drink() implements FightAction {}

  /** Bind a cut with a strip. */
  record Bind() implements FightAction {}

  /** Plant one of the charms the player carries. */
  record Plant(String charmId) implements FightAction {
    public Plant {
      Objects.requireNonNull(charmId, "charmId");
    }
  }

  /** Leave the fight. Logging out, losing the connection and a restart are this too. */
  record StepBack() implements FightAction {}

  /** Recover health outside a fight, until the next action. */
  record Rest() implements FightAction {}
}
