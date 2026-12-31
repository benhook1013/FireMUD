package net.firedevops.firemud.worldmanagement.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.grpc.Status;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

class RegionMoveFailureStatusTest {
  @Test
  void classifiesTransientStorageAndAmbiguousTransactionAsUnavailable() {
    for (RuntimeException failure :
        java.util.List.of(
            new CannotCreateTransactionException("private connection"),
            new TransactionSystemException("private commit"),
            new CannotAcquireLockException("private lock"),
            new DataAccessResourceFailureException("private resource"),
            sqlFailure("08006"),
            sqlFailure("55P03"),
            sqlFailure("40001"),
            sqlFailure("40P01"))) {
      assertEquals(Status.Code.UNAVAILABLE, RegionMoveFailureStatus.from(failure));
    }
  }

  @Test
  void doesNotCallUnexpectedInvariantsOrPermanentStorageFailuresUnavailable() {
    for (RuntimeException failure :
        java.util.List.of(
            new IllegalStateException("private invariant"),
            new NullPointerException("private bug"),
            new IllegalStateException("private invariant", new SQLException("private", "08006")),
            sqlFailure("23514"),
            sqlFailure("42601"),
            sqlFailure("XX000"))) {
      assertEquals(Status.Code.INTERNAL, RegionMoveFailureStatus.from(failure));
    }
  }

  private static RuntimeException sqlFailure(String state) {
    return new org.jooq.exception.DataAccessException(
        "private query", new SQLException("private data", state));
  }
}
