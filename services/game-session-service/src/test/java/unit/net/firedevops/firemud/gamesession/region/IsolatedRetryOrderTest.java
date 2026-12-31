package net.firedevops.firemud.gamesession.region;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class IsolatedRetryOrderTest {
  private record Retry(String label, long retryAt) {}

  @Test
  void delayedPulseRetainsTheOldestWaitingRetryAheadOfRenewedPrefix() {
    var dueOrder = List.of(new Retry("first", 3), new Retry("second", 3), new Retry("third", 3));
    assertEquals(List.of("first", "second"), firstTwo(dueOrder, 4));

    var nextPulse = List.of(new Retry("first", 7), new Retry("second", 7), dueOrder.getLast());
    assertEquals(List.of("third", "first"), firstTwo(nextPulse, 8));
  }

  @Test
  void equalRetryTimesRetainExistingOrder() {
    var dueOrder = List.of(new Retry("third", 7), new Retry("first", 7), new Retry("second", 7));
    assertEquals(List.of("third", "first"), firstTwo(dueOrder, 8));
  }

  @Test
  void olderRelativeRetryTimeSurvivesMonotonicWraparound() {
    var dueOrder =
        List.of(new Retry("newer", Long.MIN_VALUE + 1), new Retry("older", Long.MAX_VALUE));
    assertEquals(List.of("older", "newer"), firstTwo(dueOrder, Long.MIN_VALUE + 3));
  }

  private static List<String> firstTwo(List<Retry> eligibleInDueOrder, long now) {
    return IsolatedRetryOrder.oldestFirst(eligibleInDueOrder, Retry::retryAt, now).stream()
        .limit(2)
        .map(Retry::label)
        .toList();
  }
}
