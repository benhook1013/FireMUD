package net.firedevops.firemud.gamesession.region;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.StatusRuntimeException;
import java.sql.Connection;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.gamesession.repository.RegionalReadReturnUnproven;
import org.jooq.ConnectionProvider;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

class RegionLookSnapshotLoanTest {
  @Test
  void returnsTheOriginalLoanAfterACompleteSnapshot() {
    var provider = mock(ConnectionProvider.class);
    var connection = mock(Connection.class);
    when(provider.acquire()).thenReturn(connection);
    var loan = new RegionLookSnapshotLoan();
    assertThat(
            loan.<String>read(
                provider,
                () -> true,
                acquired -> {
                  assertThat(acquired).isSameAs(connection);
                  return "room";
                }))
        .isEqualTo("room");
    verify(provider).acquire();
    verify(provider).release(connection);
    assertThat(loan.returnConfirmed()).isTrue();
  }

  @Test
  void anAbandonedSnapshotDoesNotBorrowOrUseAnExpiredLoan() {
    var unused = mock(ConnectionProvider.class);
    var before = new RegionLookSnapshotLoan();
    assertThatThrownBy(() -> before.read(unused, () -> false, ignored -> "room"))
        .isInstanceOf(StatusRuntimeException.class);
    verifyNoInteractions(unused);
    assertThat(before.returnConfirmed()).isTrue();

    var provider = mock(ConnectionProvider.class);
    var connection = mock(Connection.class);
    var wanted = new AtomicBoolean(true);
    when(provider.acquire())
        .thenAnswer(ignored -> {
          wanted.set(false);
          return connection;
        });
    var after = new RegionLookSnapshotLoan();
    assertThatThrownBy(() ->
            after.read(
                provider,
                wanted::get,
                ignored -> {
                  throw new AssertionError("Snapshot must not start after abandonment");
                }))
        .isInstanceOf(StatusRuntimeException.class);
    verify(provider).release(connection);
    assertThat(after.returnConfirmed()).isTrue();
  }

  @Test
  void noTransferAndUnprovenReturnHaveDifferentCustody() {
    var provider = mock(ConnectionProvider.class);
    when(provider.acquire()).thenThrow(new DataAccessException("ordinary refusal"));
    var refused = new RegionLookSnapshotLoan();
    assertThatThrownBy(() -> refused.read(provider, () -> true, ignored -> "room"))
        .isInstanceOf(DataAccessException.class);
    assertThat(refused.returnConfirmed()).isTrue();

    var uncertainProvider = mock(ConnectionProvider.class);
    when(uncertainProvider.acquire())
        .thenThrow(new RegionalReadReturnUnproven(new IllegalStateException("return unproven")));
    var unproven = new RegionLookSnapshotLoan();
    assertThatThrownBy(() -> unproven.read(uncertainProvider, () -> true, ignored -> "room"))
        .isInstanceOf(RegionalReadReturnUnproven.class);
    assertThat(unproven.returnConfirmed()).isFalse();

    var loanProvider = mock(ConnectionProvider.class);
    var connection = mock(Connection.class);
    when(loanProvider.acquire()).thenReturn(connection);
    doThrow(new DataAccessException("return not confirmed")).when(loanProvider).release(connection);
    var returned = new RegionLookSnapshotLoan();
    assertThatThrownBy(() -> returned.read(loanProvider, () -> true, ignored -> "room"))
        .isInstanceOf(DataAccessException.class);
    verify(loanProvider).release(connection);
    assertThat(returned.returnConfirmed()).isFalse();
  }
}
