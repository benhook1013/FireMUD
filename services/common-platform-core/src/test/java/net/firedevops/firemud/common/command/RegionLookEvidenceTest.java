package net.firedevops.firemud.common.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RegionLookEvidenceTest {
  @Test
  void statementUsesTheTimeLeftAfterPreparationAndNeverAnUnlimitedZero() {
    var clock =
        new Deadline.Ticker() {
          long now;

          @Override
          public long nanoTime() {
            return now;
          }
        };
    var deadline = Deadline.after(2, TimeUnit.SECONDS, clock);
    assertEquals(1000, RegionLookEvidence.statementTimeoutMillis(null));
    assertEquals(1000, RegionLookEvidence.statementTimeoutMillis(deadline));
    clock.now = TimeUnit.MILLISECONDS.toNanos(1750);
    assertEquals(250, RegionLookEvidence.statementTimeoutMillis(deadline));
    clock.now = TimeUnit.MILLISECONDS.toNanos(1999) + 1;
    var failure =
        assertThrows(
            StatusRuntimeException.class,
            () -> RegionLookEvidence.statementTimeoutMillis(deadline));
    assertEquals(Status.Code.DEADLINE_EXCEEDED, failure.getStatus().getCode());
  }
}
