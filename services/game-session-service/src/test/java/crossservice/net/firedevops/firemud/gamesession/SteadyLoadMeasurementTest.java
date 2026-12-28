package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SteadyLoadMeasurementTest {
  private static final long START = 20_000_000_000L;

  private static long time(long millis) {
    return START + TimeUnit.MILLISECONDS.toNanos(millis);
  }

  @Test
  void delayedPollDoesNotMoveAReplyIntoAnEarlierSample() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.offer(time(500)));
    // The scheduler resumes at 1.10s and sees a reply that completed at 1.05s.
    assertTrue(window.reply(time(0), time(1050)));
    assertTrue(window.offer(time(1100)));
    assertTrue(window.reply(time(1100), time(2000)));
    assertFalse(window.reply(time(500), time(2001)));
    assertEquals(List.of(2, 1), window.waiting(window.elapsed(time(2200))));
  }

  @Test
  void offersAtOrAfterCutoffNeverCountAsSentOrUnanswered() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.offer(time(500)));
    // A delayed scheduler misses two slots and must not catch up after cutoff.
    assertFalse(window.offer(time(2000)));
    assertFalse(window.offer(time(2200)));
    assertTrue(window.finished(time(2200)));
    assertEquals(TimeUnit.SECONDS.toNanos(2), window.elapsed(time(2200)));
    assertEquals(List.of(2, 2), window.waiting(window.elapsed(time(2200))));
  }

  @Test
  void exactBoundaryOffersAndRepliesBelongToTheCorrectSample() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.reply(time(0), time(1000)));
    assertTrue(window.offer(time(1000)));
    assertTrue(window.reply(time(1000), time(1000)));
    assertTrue(window.offer(time(1500)));
    // A refusal is a completed reply too.
    assertTrue(window.reply(time(1500), time(1800)));
    assertEquals(List.of(0), window.waiting(window.elapsed(time(1900))));
    assertEquals(List.of(0, 0), window.waiting(window.elapsed(time(2000))));
  }
}
