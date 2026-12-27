package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Deadline;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AccountLineageTransactionPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  @Test
  void aLaterQueryInOneSourceStageCannotKeepTheEarlierLockForAnotherBudget() throws SQLException {
    try (var reader = POSTGRES.dataSource().getConnection();
        var blocker = POSTGRES.dataSource().getConnection()) {
      reader.setAutoCommit(false);
      blocker.setAutoCommit(false);
      var source = DSL.using(reader, SQLDialect.POSTGRES);
      var other = DSL.using(blocker, SQLDialect.POSTGRES);
      other.fetch("SELECT pg_advisory_xact_lock(2)");
      source.execute("SET LOCAL transaction_timeout = '10s'");
      source.fetch("SELECT pg_advisory_xact_lock(1)");
      assertThat(other.fetchSingle("SELECT pg_try_advisory_xact_lock(1)").get(0, Boolean.class))
          .isFalse();

      AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
          source, Deadline.after(2, TimeUnit.SECONDS));
      source.fetch("SELECT pg_sleep(0.5)");
      // A per-statement limit alone cancels the second statement (57014). The transaction
      // limit instead ends the transaction (25P04), releasing its first lock without our help.
      assertThatThrownBy(() -> source.fetch("SELECT pg_advisory_xact_lock(2)"))
          .isInstanceOfSatisfying(
              DataAccessException.class, ex -> assertThat(ex.sqlState()).isEqualTo("25P04"));
      assertThat(other.fetchSingle("SELECT pg_try_advisory_xact_lock(1)").get(0, Boolean.class))
          .isTrue();
      blocker.rollback();
    }
  }

  @Test
  void theLineageBudgetNeverExtendsStricterDatabaseTimeouts() throws SQLException {
    try (var reader = POSTGRES.dataSource().getConnection()) {
      reader.setAutoCommit(false);
      var source = DSL.using(reader, SQLDialect.POSTGRES);
      source.execute("SET LOCAL transaction_timeout = '1500ms'");
      source.execute("SET LOCAL statement_timeout = '750ms'");
      AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
          source, Deadline.after(2, TimeUnit.SECONDS));
      assertThat(source.fetchSingle("SHOW transaction_timeout").get(0, String.class))
          .isEqualTo("1500ms");
      assertThat(source.fetchSingle("SHOW statement_timeout").get(0, String.class))
          .isEqualTo("750ms");
      reader.rollback();
    }
  }
}
