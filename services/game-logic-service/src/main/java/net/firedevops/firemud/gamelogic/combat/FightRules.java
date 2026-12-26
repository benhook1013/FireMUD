package net.firedevops.firemud.gamelogic.combat;

import java.time.Duration;

/**
 * The numbers of one fight. They are game data, so callers supply them and nothing here defaults.
 *
 * <p>Games give times as real durations, which the engine converts to ticks using its tick length.
 * Every duration must be a whole number of ticks, because rounding would quietly change the
 * balance of a fight. Tick-phase ordering still affects eligibility: a sting dulls for its
 * configured duration after the tick it lands, so the earliest next hit or charm plant without a
 * cure is one tick plus that duration after the sting.
 *
 * @param playerMaxHealth the player's full health
 * @param creatureMaxHealth the creature's full health
 * @param hitDamage damage of a player's hit
 * @param heldHitDamage damage of a player's hit while the creature is held
 * @param recovery time before the player can act again after any action except stepping back
 * @param warning time from announcing a strike to it landing
 * @param stingDamage damage of a sting
 * @param dulledFor how long a sting dulls for, after the tick it lands
 * @param rakeDamage damage of a rake
 * @param rakeDamageWhenCut damage of a rake on a player who is already cut
 * @param holdFor how long a charm holds the creature for
 * @param waryFor how long the creature can't be drawn for after a fight it wasn't beaten in
 * @param creatureTimePerHealth time for the creature to regain one health while nobody fights it
 * @param beatenFor how long a beaten creature stays away for
 * @param restTimePerHealth time for a resting player to regain one health
 * @param fightAgainHealth health at which a player who lost can fight again
 * @param tickLength how long one engine tick lasts
 */
public record FightRules(
    int playerMaxHealth,
    int creatureMaxHealth,
    int hitDamage,
    int heldHitDamage,
    Duration recovery,
    Duration warning,
    int stingDamage,
    Duration dulledFor,
    int rakeDamage,
    int rakeDamageWhenCut,
    Duration holdFor,
    Duration waryFor,
    Duration creatureTimePerHealth,
    Duration beatenFor,
    Duration restTimePerHealth,
    int fightAgainHealth,
    Duration tickLength) {

  public FightRules {
    requirePositive(playerMaxHealth, "playerMaxHealth");
    requirePositive(creatureMaxHealth, "creatureMaxHealth");
    requirePositive(hitDamage, "hitDamage");
    requirePositive(heldHitDamage, "heldHitDamage");
    requirePositive(stingDamage, "stingDamage");
    requirePositive(rakeDamage, "rakeDamage");
    requirePositive(rakeDamageWhenCut, "rakeDamageWhenCut");
    requirePositive(fightAgainHealth, "fightAgainHealth");
    if (fightAgainHealth > playerMaxHealth) {
      throw new IllegalArgumentException("fightAgainHealth must not exceed playerMaxHealth");
    }
    if (!tickLength.isPositive()) {
      throw new IllegalArgumentException("tickLength must be positive");
    }
    requireWholeTicks(recovery, tickLength, "recovery");
    requireWholeTicks(warning, tickLength, "warning");
    requireWholeTicks(dulledFor, tickLength, "dulledFor");
    requireWholeTicks(holdFor, tickLength, "holdFor");
    requireWholeTicks(waryFor, tickLength, "waryFor");
    requireWholeTicks(creatureTimePerHealth, tickLength, "creatureTimePerHealth");
    requireWholeTicks(beatenFor, tickLength, "beatenFor");
    requireWholeTicks(restTimePerHealth, tickLength, "restTimePerHealth");
  }

  long recoveryTicks() {
    return recovery.dividedBy(tickLength);
  }

  long warningTicks() {
    return warning.dividedBy(tickLength);
  }

  long dulledTicks() {
    return dulledFor.dividedBy(tickLength);
  }

  long holdTicks() {
    return holdFor.dividedBy(tickLength);
  }

  long waryTicks() {
    return waryFor.dividedBy(tickLength);
  }

  long creatureTicksPerHealth() {
    return creatureTimePerHealth.dividedBy(tickLength);
  }

  long beatenTicks() {
    return beatenFor.dividedBy(tickLength);
  }

  long restTicksPerHealth() {
    return restTimePerHealth.dividedBy(tickLength);
  }

  private static void requirePositive(int value, String name) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }

  private static void requireWholeTicks(Duration value, Duration tickLength, String name) {
    if (!value.isPositive()
        || !tickLength.multipliedBy(value.dividedBy(tickLength)).equals(value)) {
      throw new IllegalArgumentException(name + " must be a positive whole number of ticks");
    }
  }
}
