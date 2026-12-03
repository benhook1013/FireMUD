package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CanonicalGameplayRegionOwnerTransferFreshnessTest {
  private final AtomicLong monotonicMillis = new AtomicLong();
  private final Deadline.Ticker ticker =
      new Deadline.Ticker() {
        @Override
        public long nanoTime() {
          return TimeUnit.MILLISECONDS.toNanos(monotonicMillis.get());
        }
      };

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shortestObservationRemainsExpiredAfterWallClockMovesBack(boolean shorterFirst) {
    var wallMillis = new AtomicLong(9_500L);
    Clock clock = mock(Clock.class);
    when(clock.millis()).thenAnswer(ignored -> wallMillis.get());
    var shorter = observation(11_000L, 300);
    var longer = observation(10_000L, 450);
    var freshness =
        new CanonicalGameplayRegionOwnerTransferRepository.Freshness(20_000L, expiresIn(900))
            .limitTo(shorterFirst ? shorter : longer)
            .limitTo(shorterFirst ? longer : shorter);

    assertThat(freshness.isExpired(clock)).isFalse();
    monotonicMillis.set(299);
    assertThat(freshness.isExpired(clock)).isFalse();

    wallMillis.set(8_000L);
    monotonicMillis.set(300);
    assertThatThrownBy(() -> freshness.requireLive(clock))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void earliestWallExpiryStillBoundsTheOperation() {
    Clock clock = mock(Clock.class);
    when(clock.millis()).thenReturn(10_000L);
    var freshness =
        new CanonicalGameplayRegionOwnerTransferRepository.Freshness(20_000L, expiresIn(900))
            .limitTo(observation(11_000L, 300))
            .limitTo(observation(10_000L, 450));

    assertThat(freshness.isExpired(clock)).isTrue();
  }

  @Test
  void earliestWallExpiryBoundsTheOperationWhenObservedFirst() {
    Clock clock = mock(Clock.class);
    when(clock.millis()).thenReturn(10_000L);
    var freshness =
        new CanonicalGameplayRegionOwnerTransferRepository.Freshness(20_000L, expiresIn(900))
            .limitTo(observation(10_000L, 450))
            .limitTo(observation(11_000L, 300));

    assertThat(freshness.isExpired(clock)).isTrue();
  }

  private Deadline expiresIn(long millis) {
    return Deadline.after(millis, TimeUnit.MILLISECONDS, ticker);
  }

  private CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation observation(
      long wallExpiry, long monotonicLifetime) {
    var observation = mock(CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation.class);
    when(observation.expiresAtEpochMillis()).thenReturn(wallExpiry);
    when(observation.observationDeadline()).thenReturn(expiresIn(monotonicLifetime));
    return observation;
  }
}
