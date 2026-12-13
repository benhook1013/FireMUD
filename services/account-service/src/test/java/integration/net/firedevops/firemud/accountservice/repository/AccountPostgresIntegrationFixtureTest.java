package integration.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AccountPostgresIntegrationFixtureTest {
  @Test
  void durablePrimaryCommandRequiresFlushedLocalCommits() {
    assertThat(AccountPostgresIntegrationFixture.durablePostgresCommand())
        .containsExactly("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on");
  }

  @Test
  void acceptsDurablePrimarySettings() {
    assertThatCode(() ->
            AccountPostgresIntegrationFixture.validateDurablePrimarySettings(false, "on", "on"))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsRecoveryAndUnflushedCommitSettings() {
    assertRejectedSettings(true, "on", "on");
    assertRejectedSettings(false, "off", "on");
    assertRejectedSettings(false, "on", "off");
  }

  @Test
  void rejectsMissingOrReplacedDatabaseIdentity() {
    assertThatCode(
            () -> AccountPostgresIntegrationFixture.requireDatabaseIdentity("owned", 19, 19L))
        .doesNotThrowAnyException();
    assertThatThrownBy(
            () -> AccountPostgresIntegrationFixture.requireDatabaseIdentity("owned", 19, 20L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("database identity changed");
    assertThatThrownBy(
            () -> AccountPostgresIntegrationFixture.requireDatabaseIdentity("owned", 19, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("database identity changed");
  }

  private static void assertRejectedSettings(
      boolean inRecovery, String fsync, String synchronousCommit) {
    assertThatThrownBy(() ->
            AccountPostgresIntegrationFixture.validateDurablePrimarySettings(
                inRecovery, fsync, synchronousCommit))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Durable PostgreSQL primary required");
  }
}
