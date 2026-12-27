package net.firedevops.firemud.gamelogic.combat;

/** A lasting harm with its own cure. */
public enum Affliction {
  /** Stops HIT and PLANT until it wears off or a vial is drunk. */
  DULLED,
  /** Makes the next rake deeper until it is bound with a strip. */
  CUT
}
