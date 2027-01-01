package net.firedevops.firemud.gamesession.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RegionalLeaseValidityTest {
  @Test
  void exhaustedConservativeProofHasNoLocalLifetime() {
    assertEquals(0, RegionalLeaseValidity.conservativeNanos(0));
    assertEquals(0, RegionalLeaseValidity.conservativeNanos(1));
  }

  @Test
  void positiveConservativeProofIsStrictlyShorter() {
    for (long milliseconds : new long[] {2, 3, 60_000, Integer.MAX_VALUE}) {
      long duration = RegionalLeaseValidity.conservativeNanos(milliseconds);
      assertEquals(TimeUnit.MILLISECONDS.toNanos(milliseconds - 1), duration);
      assertTrue(duration < TimeUnit.MILLISECONDS.toNanos(milliseconds));
    }
  }
}
