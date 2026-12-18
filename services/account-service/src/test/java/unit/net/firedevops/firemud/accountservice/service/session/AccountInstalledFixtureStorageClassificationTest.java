package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

class AccountInstalledFixtureStorageClassificationTest {
  @Test
  void distinguishesTypedStorageOutagesFromOtherFailures() {
    assertThat(
            AccountInstalledFixtureReadiness.isStorageUnavailable(
                new DataAccessResourceFailureException("unused synthetic detail")))
        .isTrue();
    assertThat(
            AccountInstalledFixtureReadiness.isStorageUnavailable(
                new CannotCreateTransactionException("unused synthetic detail")))
        .isTrue();
    assertThat(
            AccountInstalledFixtureReadiness.isStorageUnavailable(
                new IllegalStateException(new SQLException("unused synthetic detail", "08006"))))
        .isTrue();
    assertThat(
            AccountInstalledFixtureReadiness.isStorageUnavailable(
                new IllegalStateException(new SQLException("unused synthetic detail", "23514"))))
        .isFalse();
    assertThat(
            AccountInstalledFixtureReadiness.isStorageUnavailable(
                new AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException()))
        .isFalse();
  }
}
