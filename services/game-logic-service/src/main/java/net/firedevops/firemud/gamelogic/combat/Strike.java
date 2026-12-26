package net.firedevops.firemud.gamelogic.combat;

/** A blow the creature announces before it lands. */
public enum Strike {
  /** Hurts, then dulls. */
  STING,
  /** Hurts, more if the player is already cut, then cuts. */
  RAKE;

  Strike other() {
    return this == STING ? RAKE : STING;
  }
}
