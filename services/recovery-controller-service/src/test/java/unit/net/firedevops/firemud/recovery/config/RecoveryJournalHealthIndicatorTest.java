package net.firedevops.firemud.recovery.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.Status;

@ResourceLock("postgresql-driver-protocol-logger")
class RecoveryJournalHealthIndicatorTest {
  private static final Logger DRIVER_LOGGER =
      Logger.getLogger("org.postgresql.core.v3.QueryExecutorImpl");

  private Level priorDriverLogLevel;

  @BeforeEach
  void disableDriverTracing() {
    priorDriverLogLevel = DRIVER_LOGGER.getLevel();
    DRIVER_LOGGER.setLevel(Level.INFO);
  }

  @AfterEach
  void restoreDriverLogLevel() {
    DRIVER_LOGGER.setLevel(priorDriverLogLevel);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  void successfulBaselineValidationQualifiesBothStartupAndRestart(int newMigrations) {
    var gate = new RecoveryJournalHealthIndicator();
    var flyway = mock(Flyway.class);
    var strategy = new RecoveryControllerOwnerConfiguration().recoveryFlywayMigrationStrategy(gate);
    var migration = new MigrateResult("13.13.0", "fixture", "recovery_control", "PostgreSQL");
    migration.setMigrationsExecuted(newMigrations);
    when(flyway.migrate()).thenReturn(migration);
    when(flyway.validateWithResult())
        .thenAnswer(ignored -> {
          assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
          return validation(true, 1);
        });
    var history = mock(MigrationInfoService.class);
    var baseline = migrationInfo(CoreMigrationType.SQL, MigrationState.SUCCESS, "1");
    when(flyway.info()).thenReturn(history);
    when(history.applied()).thenReturn(new MigrationInfo[] {baseline});
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
    strategy.migrate(flyway);
    var sequence = inOrder(flyway);
    sequence.verify(flyway).migrate();
    sequence.verify(flyway).validateWithResult();
    sequence.verify(flyway).info();
    assertThat(gate.health().getStatus()).isEqualTo(Status.UP);
    DRIVER_LOGGER.setLevel(Level.FINEST);
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void failedValidationLeavesReadinessDown() {
    var gate = new RecoveryJournalHealthIndicator();
    var flyway = mock(Flyway.class);
    var strategy = new RecoveryControllerOwnerConfiguration().recoveryFlywayMigrationStrategy(gate);
    when(flyway.validateWithResult()).thenReturn(validation(false, 1));

    assertThatThrownBy(() -> strategy.migrate(flyway))
        .isInstanceOf(FlywayException.class)
        .hasMessage("Recovery Flyway must validate the applied SQL V1 migration");
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @ParameterizedTest
  @CsvSource({"SCHEMA,SUCCESS,", "JDBC,SUCCESS,1", "SQL,FAILED,1", "SQL,SUCCESS,2"})
  void otherHistoryDoesNotQualifyReadiness(
      CoreMigrationType type, MigrationState state, String version) {
    var gate = new RecoveryJournalHealthIndicator();
    var flyway = mock(Flyway.class);
    var strategy = new RecoveryControllerOwnerConfiguration().recoveryFlywayMigrationStrategy(gate);
    var history = mock(MigrationInfoService.class);
    var otherMigration = migrationInfo(type, state, version);
    when(flyway.validateWithResult()).thenReturn(validation(true, 1));
    when(flyway.info()).thenReturn(history);
    when(history.applied()).thenReturn(new MigrationInfo[] {otherMigration});

    assertThatThrownBy(() -> strategy.migrate(flyway))
        .isInstanceOf(FlywayException.class)
        .hasMessage("Recovery Flyway must validate the applied SQL V1 migration");
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
  }

  private static MigrationInfo migrationInfo(
      CoreMigrationType type, MigrationState state, String version) {
    var migration = mock(MigrationInfo.class);
    when(migration.getVersion())
        .thenReturn(version == null ? null : MigrationVersion.fromVersion(version));
    when(migration.getType()).thenReturn(type);
    when(migration.getState()).thenReturn(state);
    return migration;
  }

  private static ValidateResult validation(boolean successful, int count) {
    return new ValidateResult(
        "test", "recovery_control", null, successful, count, List.of(), List.of());
  }
}
