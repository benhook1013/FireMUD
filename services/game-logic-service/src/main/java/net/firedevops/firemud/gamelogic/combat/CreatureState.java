package net.firedevops.firemud.gamelogic.combat;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The creature's side of a fight, which outlasts the fight itself.
 *
 * @param mode whether it is quiet, fighting or beaten
 * @param health its health on {@code healthAt}; use {@link #healthAt(FightRules, long)} to read it
 *     later, because a quiet creature recovers without being updated
 * @param healthAt the tick {@code health} was true on
 * @param drawableAt first tick a player can start a fight with it
 * @param heldUntil first tick it is no longer held on, or 0 if nothing holds it
 * @param announced the strike on its way, if any
 * @param recent up to two of this fight's latest announced strikes, oldest first
 */
public record CreatureState(
    Mode mode,
    int health,
    long healthAt,
    long drawableAt,
    long heldUntil,
    Optional<AnnouncedStrike> announced,
    List<Strike> recent) {

  /** What the creature is doing. */
  public enum Mode {
    /** Nobody is fighting it, and it recovers. */
    QUIET,
    /** One player is fighting it. */
    FIGHTING,
    /** It was driven off, and stays away until {@code drawableAt}. */
    BEATEN
  }

  public CreatureState {
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(announced, "announced");
    recent = List.copyOf(recent);
    if (health < 0) {
      throw new IllegalArgumentException("creature health can't be negative");
    }
    if (mode != Mode.FIGHTING && (heldUntil != 0 || announced.isPresent())) {
      throw new IllegalArgumentException("only a fighting creature can be held or strike");
    }
  }

  /** An unhurt creature that can be drawn at once. */
  public static CreatureState fresh(FightRules rules) {
    return quiet(rules.creatureMaxHealth(), 0, 0);
  }

  static CreatureState quiet(int health, long tick, long drawableAt) {
    return new CreatureState(Mode.QUIET, health, tick, drawableAt, 0, Optional.empty(), List.of());
  }

  static CreatureState beaten(long tick, long drawableAt) {
    return new CreatureState(Mode.BEATEN, 0, tick, drawableAt, 0, Optional.empty(), List.of());
  }

  /** Its health on this tick, counting what it has recovered since {@code healthAt}. */
  public int healthAt(FightRules rules, long tick) {
    return switch (mode) {
      case FIGHTING -> health;
      case BEATEN -> tick < drawableAt ? 0 : rules.creatureMaxHealth();
      case QUIET -> {
        long regained = Math.max(0, tick - healthAt) / rules.creatureTicksPerHealth();
        yield (int) Math.min(rules.creatureMaxHealth(), health + regained);
      }
    };
  }

  /** Whether it is held on this tick. */
  public boolean heldAt(long tick) {
    return tick < heldUntil;
  }
}
