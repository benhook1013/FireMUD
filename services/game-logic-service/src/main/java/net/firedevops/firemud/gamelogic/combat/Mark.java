package net.firedevops.firemud.gamelogic.combat;

import java.util.Objects;

/** One mark on a charm. Higher numbers act first. */
public record Mark(int number, Kind kind) {
  public Mark {
    Objects.requireNonNull(kind, "kind");
  }

  /** What a mark does. */
  public enum Kind {
    /** Lifts the creature's shutter until the charm's last mark has acted. */
    OPEN,
    /** Holds the creature and cancels its announced strike, but only while the shutter is up. */
    HOLD
  }
}
