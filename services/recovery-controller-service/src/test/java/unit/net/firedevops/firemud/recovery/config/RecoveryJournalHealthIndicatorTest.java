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
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

  @Test
  void onlySuccessfulStartupValidationQualifiesReadiness() {
    var gate = new RecoveryJournalHealthIndicator();
    var flyway = mock(Flyway.class);
    var strategy = new RecoveryControllerOwnerConfiguration().recoveryFlywayMigrationStrategy(gate);
    when(flyway.validateWithResult())
        .thenAnswer(ignored -> {
          assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
          return validation(true, 1);
        });
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
    strategy.migrate(flyway);
    var sequence = inOrder(flyway);
    sequence.verify(flyway).migrate();
    sequence.verify(flyway).validateWithResult();
    assertThat(gate.health().getStatus()).isEqualTo(Status.UP);
    DRIVER_LOGGER.setLevel(Level.FINEST);
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @ParameterizedTest
  @CsvSource({"false,1", "true,0"})
  void failedOrEmptyValidationLeavesReadinessDown(boolean successful, int count) {
    var gate = new RecoveryJournalHealthIndicator();
    var flyway = mock(Flyway.class);
    var strategy = new RecoveryControllerOwnerConfiguration().recoveryFlywayMigrationStrategy(gate);
    when(flyway.validateWithResult()).thenReturn(validation(successful, count));

    assertThatThrownBy(() -> strategy.migrate(flyway))
        .isInstanceOf(FlywayException.class)
        .hasMessage("Recovery Flyway must validate a nonempty migration history");
    assertThat(gate.health().getStatus()).isEqualTo(Status.DOWN);
  }

  private static ValidateResult validation(boolean successful, int count) {
    return new ValidateResult(
        "test", "recovery_control", null, successful, count, List.of(), List.of());
  }
}
