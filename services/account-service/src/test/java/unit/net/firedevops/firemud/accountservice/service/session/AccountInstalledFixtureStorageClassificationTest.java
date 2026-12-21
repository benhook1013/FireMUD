package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Status;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

class AccountInstalledFixtureStorageClassificationTest {
  @Test
  void onlyRecognizedPreClaimStorageOutagesAreTransientForDelivery() {
    var outage = new DataAccessResourceFailureException("unused synthetic detail");
    assertThat(AccountInstalledFixtureReadiness.deliveryFailureStatus(false, outage))
        .isSameAs(Status.UNAVAILABLE);
    assertThat(AccountInstalledFixtureReadiness.deliveryFailureStatus(true, outage))
        .isSameAs(Status.FAILED_PRECONDITION);
    var inconsistent = new AccountJwtValidatorInventorySource.InventoryUnavailableException();
    assertThat(AccountInstalledFixtureReadiness.deliveryFailureStatus(false, inconsistent))
        .isSameAs(Status.FAILED_PRECONDITION);
  }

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
