package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Status;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/** Transport classification, not evidence that a regional mutation did or did not commit. */
final class RegionMoveFailureStatus {
  private RegionMoveFailureStatus() {}

  static Status.Code from(RuntimeException failure) {
    if (failure instanceof CannotCreateTransactionException
        || failure instanceof TransactionSystemException) {
      // The transaction could not be entered or its completion could be ambiguous.
      return Status.Code.UNAVAILABLE;
    }
    if (failure instanceof DataAccessException
        || failure instanceof org.jooq.exception.DataAccessException) {
      var storageStatus = WorldPreparationStorageFailureStatus.from(failure);
      if (storageStatus == Status.Code.UNAVAILABLE || storageStatus == Status.Code.ABORTED) {
        return Status.Code.UNAVAILABLE;
      }
    }
    return Status.Code.INTERNAL;
  }
}
