package net.firedevops.firemud.accountservice.repository;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.zaxxer.hikari.HikariDataSource;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Context;
import io.grpc.Deadline;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

  private enum Stop {
    CANCELLATION,
    CALLER_DEADLINE,
    OWNER_LIMIT
  }

  @ParameterizedTest
  @EnumSource(Stop.class)
  void lineageReadLeavesThePoolQueueWhileTheOnlyConnectionIsStillHeld(Stop stop) throws Exception {
    try (var pool = new HikariDataSource();
        var reader = Executors.newSingleThreadExecutor();
        var timer = Executors.newSingleThreadScheduledExecutor()) {
      pool.setDataSource(POSTGRES.dataSource());
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(0);
      pool.setConnectionTimeout(10_000);
      var registry = mock(AccountGameplayDelegationTokenRegistry.class);
      var owner =
          new AccountOriginalNewBoundGameplayCredentialOwner(
              pool,
              "test",
              mock(AccountGameplayAdmissionCallerVerifier.class),
              mock(AccountGameplayDelegationSigner.class),
              registry,
              mock(AccountResponseEnvelopeCryptography.class),
              Clock.systemUTC());
      var lineage =
          new OriginalNewLineage(
              UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
      var peer =
          GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service")
              .orElseThrow();
      var authenticated = Context.ROOT.withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
      try (var held = pool.getConnection();
          var caller =
              stop == Stop.CALLER_DEADLINE
                  ? authenticated.withDeadlineAfter(900, MILLISECONDS, timer)
                  : authenticated.withCancellation()) {
        var stats = pool.getHikariPoolMXBean();
        long started = System.nanoTime();
        var read = reader.submit(caller.wrap(() -> owner.requireActiveLineage(lineage)));
        await("lineage read waiting for the only connection")
            .pollInterval(10, MILLISECONDS)
            .atMost(1_500, MILLISECONDS)
            .until(() -> stats.getThreadsAwaitingConnection() == 1);
        if (stop == Stop.CANCELLATION) {
          assertThat(read.isDone()).isFalse();
          started = System.nanoTime();
          caller.cancel(null);
        }

        // Returning an error alone could leave a worker waiting for Hikari's ten-second timeout.
        long limit =
            switch (stop) {
              case CANCELLATION -> 1_000;
              case CALLER_DEADLINE -> 1_700;
              case OWNER_LIMIT -> 3_500;
            };
        await("caller and database borrower both finished")
            .pollInterval(10, MILLISECONDS)
            .atMost(limit, MILLISECONDS)
            .until(() -> read.isDone() && stats.getThreadsAwaitingConnection() == 0);
        long elapsed = NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isLessThan(limit);
        if (stop == Stop.CALLER_DEADLINE) assertThat(elapsed).isGreaterThanOrEqualTo(700);
        if (stop == Stop.OWNER_LIMIT) assertThat(elapsed).isGreaterThanOrEqualTo(1_800);
        assertThatThrownBy(read::get)
            .isInstanceOf(ExecutionException.class)
            .cause()
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
        assertThat(held.isClosed()).isFalse();
        assertThat(stats.getActiveConnections()).isOne();
        verifyNoInteractions(registry);
      }
    }
  }
}
