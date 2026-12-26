package net.firedevops.firemud.gamelogic.combat;

import java.util.Objects;

/** A strike on its way, and the tick it lands on. */
public record AnnouncedStrike(Strike strike, long landsAt) {
  public AnnouncedStrike {
    Objects.requireNonNull(strike, "strike");
  }
}
