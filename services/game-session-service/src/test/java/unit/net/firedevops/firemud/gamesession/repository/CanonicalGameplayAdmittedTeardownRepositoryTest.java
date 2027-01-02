package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLTimeoutException;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.Work;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.postgresql.jdbc.PgStatement;

/** Real jOOQ statement preparation over fabricated JDBC connections. */
class CanonicalGameplayAdmittedTeardownRepositoryTest {
  @Test
  void networkLimitKeepsShorterTimeoutsAndReturnsAnUnusableLoan() throws Exception {
    var pool = mock(DataSource.class);
    var first = mock(Connection.class);
    var failed = mock(Connection.class);
    when(pool.getConnection()).thenReturn(first, failed);
    when(first.getNetworkTimeout()).thenReturn(500);
    when(failed.getNetworkTimeout()).thenThrow(new SQLTimeoutException());
    var recovery = new RegionalPlayConfiguration.RecoveryConnections(pool);
    try (var loan = recovery.acquire()) {
      assertThat(loan).isSameAs(first);
      verify(first, never()).setNetworkTimeout(any(), anyInt());
    }
    assertThatThrownBy(recovery::acquire).hasCauseInstanceOf(SQLTimeoutException.class);
    verify(failed).close();
  }

  @Test
  void acquisitionRefusalIsDistinctFromAnUnconfirmedReturn() throws Exception {
    var unavailable = mock(DataSource.class);
    when(unavailable.getConnection()).thenThrow(new SQLTimeoutException());
    var refused = new RegionalPlayConfiguration.RecoveryConnections(unavailable);
    assertThatThrownBy(refused::acquire)
        .isInstanceOf(DataAccessException.class)
        .isNotInstanceOf(RegionalReadReturnUnproven.class);

    var pool = mock(DataSource.class);
    var loan = mock(Connection.class);
    when(pool.getConnection()).thenReturn(loan);
    when(loan.getNetworkTimeout()).thenThrow(new SQLTimeoutException());
    doThrow(new java.sql.SQLException("return not confirmed")).when(loan).close();
    var unproven = new RegionalPlayConfiguration.RecoveryConnections(pool);
    assertThatThrownBy(unproven::acquire).isInstanceOf(RegionalReadReturnUnproven.class);
    verify(loan).close();
  }

  @ParameterizedTest
  @CsvSource({"0,0,2000", "10,9000,2000", "1,0,1000", "1,250,250", "8,1750,1750"})
  void cancellationLeavesReadsAndAutocommitClaimsUnconfirmed(
      int callerSeconds, long driverMillis, long expectedMillis) throws Exception {
    var settings = new Settings().withQueryTimeout(callerSeconds);
    var pool = mock(DataSource.class);
    var dsl = DSL.using(pool, SQLDialect.POSTGRES, settings);
    var repository = new CanonicalGameplayAdmittedTeardownRepository(dsl);
    UUID id = UUID.randomUUID();
    var work = mock(Work.class);
    when(work.logoutId()).thenReturn(id);
    var receipt = mock(FinalizedCapacityTerminalReceipt.class);
    when(work.receipt()).thenReturn(receipt);
    var attempts =
        List.<Runnable>of(
            () -> repository.read(id),
            () -> repository.readUnresolvedFinal(id),
            () -> repository.retainedReceipt(work),
            () -> repository.claim(Duty.FINAL, 1, java.util.Set.of()),
            () -> repository.claim(Duty.RELEASE, 1, java.util.Set.of()),
            () -> repository.claim(Duty.RECEIPT, 1, java.util.Set.of()),
            () -> repository.claimReceipt(id));

    for (Runnable attempt : attempts) {
      var connection = mock(Connection.class);
      var statement = mock(PreparedStatement.class);
      var pg = mock(PgStatement.class);
      when(pool.getConnection()).thenReturn(connection);
      when(connection.getAutoCommit()).thenReturn(true);
      try (var unstubbed = connection.prepareStatement(anyString())) {
        when(unstubbed).thenReturn(statement);
      }
      when(statement.unwrap(PgStatement.class)).thenReturn(pg);
      when(pg.getQueryTimeoutMs()).thenReturn(driverMillis);
      when(statement.execute()).thenThrow(new SQLTimeoutException("Cancelled", "57014"));

      assertThatThrownBy(attempt::run)
          .isInstanceOfSatisfying(
              DataAccessException.class, e -> assertThat(e.sqlState()).isEqualTo("57014"));
      // One owner statement only. Server-side statement_timeout remains independent.
      var query = ArgumentCaptor.forClass(String.class);
      try (var _ = verify(connection).prepareStatement(query.capture());
          var _ = verify(connection, never()).createStatement()) {
        assertThat(query.getValue())
            .contains("FROM game_session_")
            .doesNotContainIgnoringCase("statement_timeout");
      }
      verify(statement, never()).setQueryTimeout(anyInt());
      if (expectedMillis == driverMillis) {
        verify(pg).getQueryTimeoutMs();
        verify(pg, never()).setQueryTimeoutMs(anyLong());
      } else {
        verify(pg).setQueryTimeoutMs(expectedMillis);
      }
      verify(statement).close();
      verify(connection, never()).setAutoCommit(anyBoolean());
      verify(connection, never()).commit();
      verify(connection, never()).rollback();
      verify(connection).close();
      assertThat(dsl.settings().getQueryTimeout()).isEqualTo(callerSeconds);
    }
  }

  @Test
  void claimsRefuseAnAlreadyOpenTransactionBeforePreparingSql() throws Exception {
    var connection = mock(Connection.class);
    when(connection.getAutoCommit()).thenReturn(false);
    var repository =
        new CanonicalGameplayAdmittedTeardownRepository(DSL.using(connection, SQLDialect.POSTGRES));
    assertThatThrownBy(() -> repository.claimReceipt(UUID.randomUUID()))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    try (var _ = verify(connection, never()).prepareStatement(anyString())) {
      verify(connection, never()).setAutoCommit(anyBoolean());
    }
  }
}
