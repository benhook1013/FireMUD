package net.firedevops.firemud.recovery.config;

import net.firedevops.firemud.recovery.journal.JooqInitialGameplayReleaseJournal;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/** Startup migration qualification. Boot's db contributor checks ongoing connectivity. */
final class RecoveryJournalHealthIndicator implements HealthIndicator {
  private volatile boolean migrationsValidated;

  void markMigrationsValidated() {
    migrationsValidated = true;
  }

  @Override
  public Health health() {
    return migrationsValidated && JooqInitialGameplayReleaseJournal.driverLoggingIsRedacted()
        ? Health.up().build()
        : Health.down().build();
  }
}
