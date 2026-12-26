package net.firedevops.firemud.gamelogic.combat;

/**
 * The numbers of one fight. They are game data, so callers supply them and nothing here defaults.
 *
 * @param playerMaxHealth the player's full health
 * @param creatureMaxHealth the creature's full health
 * @param hitDamage damage of a player's hit
 * @param heldHitDamage damage of a player's hit while the creature is held
 * @param recoveryTicks ticks before the player can act again after any action except stepping back
 * @param warningTicks ticks from announcing a strike to it landing
 * @param stingDamage damage of a sting
 * @param dulledTicks ticks a sting dulls for, after the tick it lands
 * @param rakeDamage damage of a rake
 * @param rakeDamageWhenCut damage of a rake on a player who is already cut
 * @param holdTicks ticks a charm holds the creature for
 * @param waryTicks ticks the creature can't be drawn for after a fight it wasn't beaten in
 * @param creatureTicksPerHealth ticks for the creature to regain one health while nobody fights it
 * @param beatenTicks ticks a beaten creature stays away for
 * @param restTicksPerHealth ticks for a resting player to regain one health
 * @param fightAgainHealth health at which a player who lost can fight again
 */
public record FightRules(
    int playerMaxHealth,
    int creatureMaxHealth,
    int hitDamage,
    int heldHitDamage,
    int recoveryTicks,
    int warningTicks,
    int stingDamage,
    int dulledTicks,
    int rakeDamage,
    int rakeDamageWhenCut,
    int holdTicks,
    int waryTicks,
    int creatureTicksPerHealth,
    int beatenTicks,
    int restTicksPerHealth,
    int fightAgainHealth) {

  public FightRules {
    requirePositive(playerMaxHealth, "playerMaxHealth");
    requirePositive(creatureMaxHealth, "creatureMaxHealth");
    requirePositive(hitDamage, "hitDamage");
    requirePositive(heldHitDamage, "heldHitDamage");
    requirePositive(recoveryTicks, "recoveryTicks");
    requirePositive(warningTicks, "warningTicks");
    requirePositive(stingDamage, "stingDamage");
    requirePositive(dulledTicks, "dulledTicks");
    requirePositive(rakeDamage, "rakeDamage");
    requirePositive(rakeDamageWhenCut, "rakeDamageWhenCut");
    requirePositive(holdTicks, "holdTicks");
    requirePositive(waryTicks, "waryTicks");
    requirePositive(creatureTicksPerHealth, "creatureTicksPerHealth");
    requirePositive(beatenTicks, "beatenTicks");
    requirePositive(restTicksPerHealth, "restTicksPerHealth");
    requirePositive(fightAgainHealth, "fightAgainHealth");
    if (fightAgainHealth > playerMaxHealth) {
      throw new IllegalArgumentException("fightAgainHealth must not exceed playerMaxHealth");
    }
  }

  private static void requirePositive(int value, String name) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
