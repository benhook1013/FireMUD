package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OperationDeadlineTest {
  private static final long WALL_MILLIS = 10_000L;
  private static final Clock WALL_CLOCK =
      Clock.fixed(Instant.ofEpochMilli(WALL_MILLIS), ZoneOffset.UTC);

  @ParameterizedTest
  @CsvSource({"8000,7000,5000", "1200,3000,1200", "3500,800,800"})
  void composesOnlyEarlierLimits(long nativeLimit, long wallLimit, long expected) {
    var time = new ManualTicker();
    var operation = OperationDeadline.testing(time);
    var child =
        operation
            .withLimit(Deadline.after(nativeLimit, TimeUnit.MILLISECONDS, time))
            .withWallLimit(WALL_CLOCK, WALL_MILLIS + wallLimit);

    time.advance(200);

    assertThat(child.toGrpcDeadline().timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(expected - 200);
    assertThat(child.toSqlStatementTimeout()).isEqualTo(expected - 200);
    assertThat(operation.toSqlStatementTimeout()).isEqualTo(4_800L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void earliestEvidenceLimitWinsInEitherOrderAfterAWallClockStep(boolean shorterFirst) {
    var time = new ManualTicker();
    var operation = OperationDeadline.testing(time);
    var shortObservation = Deadline.after(300, TimeUnit.MILLISECONDS, time);
    var longObservation = Deadline.after(450, TimeUnit.MILLISECONDS, time);
    var child =
        operation
            .withLimit(shorterFirst ? shortObservation : longObservation)
            .withLimit(shorterFirst ? longObservation : shortObservation)
            .withWallLimit(WALL_CLOCK, WALL_MILLIS + 500);
    assertThat(child.withWallLimit(WALL_CLOCK, WALL_MILLIS).isExpired()).isTrue();

    time.advance(299);
    assertThat(child.isExpired()).isFalse();
    var earlierWall = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);
    time.advance(1);
    assertThat(child.withWallLimit(earlierWall, WALL_MILLIS + 500).isExpired()).isTrue();
  }

  @Test
  void convertsFromTheNativeBudgetEvenWhenTheApplicationClockSteps() {
    var time = new ManualTicker();
    var operation = OperationDeadline.testing(time).withWallLimit(WALL_CLOCK, WALL_MILLIS + 2_000);
    time.advance(200);
    var steppedClock = Clock.fixed(Instant.ofEpochMilli(100L), ZoneOffset.UTC);

    assertThat(operation.toEpochCutoff(steppedClock)).isEqualTo(1_900L);
    assertThat(
            operation.toRedisCutoff(() -> {
              time.advance(300);
              return 75_000L;
            }))
        .isEqualTo(76_500L);
    assertThat(operation.toSqlStatementTimeout()).isEqualTo(1_500L);

    time.advance(1_500);
    assertThat(operation.isExpired()).isTrue();
    assertThatThrownBy(operation::toSqlStatementTimeout).isInstanceOf(IllegalStateException.class);
  }

  private static final class ManualTicker extends Deadline.Ticker {
    private long elapsedNanos;

    @Override
    public long nanoTime() {
      return elapsedNanos;
    }

    void advance(long millis) {
      elapsedNanos += TimeUnit.MILLISECONDS.toNanos(millis);
    }
  }
}
