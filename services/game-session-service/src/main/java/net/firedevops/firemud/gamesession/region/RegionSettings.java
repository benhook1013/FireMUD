package net.firedevops.firemud.gamesession.region;

import net.firedevops.firemud.gamesession.region.RegionCommands.Budget;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Operator limits. The target is only watched and never cuts a call off. Cadence is checked at
 * installation and cannot change inside an epoch.
 */
@ConfigurationProperties("firemud.regions")
public record RegionSettings(
    @DefaultValue("250") int intervalMs,
    @DefaultValue("80") int targetMs,
    @DefaultValue("60000") int leaseMs,
    @DefaultValue("8") int workers,
    @DefaultValue("2") int perWorld,
    @DefaultValue("4") int recoveryWorkers,
    @DefaultValue("4") int renewalWorkers,
    @DefaultValue("3") int alertAfterAttempts,
    @DefaultValue("256") int actions,
    @DefaultValue("128") int effects,
    @DefaultValue("8") int effectsPerTarget) {
  public RegionSettings {
    if (intervalMs < 1
        || targetMs < 1
        || leaseMs < 3
        || perWorld < 1
        || workers <= perWorld
        || recoveryWorkers < 2
        || renewalWorkers < 2
        || alertAfterAttempts < 1
        || actions < 1
        || effects < 1
        || effectsPerTarget < 1) {
      throw new IllegalArgumentException("Invalid regional timing, isolation or capacity");
    }
  }

  public Budget budget() {
    // MOVE costs one unit. The independent effect reserve is unavailable to MOVE.
    return new Budget(actions, actions, effects, effects, effectsPerTarget);
  }
}
