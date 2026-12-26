package net.firedevops.firemud.gamelogic.combat;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The player's side of a fight, which outlasts the fight itself.
 *
 * @param health current health, never below 1
 * @param readyAt first tick the player can act on
 * @param waiting the command to run on that tick, if one was sent while recovering
 * @param dulledUntil first tick the player is no longer dulled on
 * @param cut whether the player has an unbound cut
 * @param vials vials left
 * @param strips strips left
 * @param charms charms carried and not yet spent, by id
 * @param restedAt while resting, the tick the last health was regained or resting began
 * @param down whether the player lost and has not recovered enough to fight again
 */
public record PlayerState(
    int health,
    long readyAt,
    Optional<FightAction> waiting,
    long dulledUntil,
    boolean cut,
    int vials,
    int strips,
    Map<String, Charm> charms,
    Optional<Long> restedAt,
    boolean down) {

  public PlayerState {
    Objects.requireNonNull(waiting, "waiting");
    Objects.requireNonNull(restedAt, "restedAt");
    charms = Map.copyOf(charms);
    if (health < 1) {
      throw new IllegalArgumentException("player health must be at least 1");
    }
    if (vials < 0 || strips < 0) {
      throw new IllegalArgumentException("supplies can't be negative");
    }
  }

  /** A rested, unhurt player who can act at once. */
  public static PlayerState fresh(
      FightRules rules, int vials, int strips, Map<String, Charm> charms) {
    return new PlayerState(
        rules.playerMaxHealth(),
        0,
        Optional.empty(),
        0,
        false,
        vials,
        strips,
        charms,
        Optional.empty(),
        false);
  }

  /** Whether the player is dulled on this tick. */
  public boolean dulledAt(long tick) {
    return tick < dulledUntil;
  }
}
