package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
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
  @CsvSource({"8000,8000", "15000,8000", "7999,7999", "6500,6500", "3000,3000"})
  void theLeaseEndsAFinalAdmissionThatHasLessThanItsOwnCapLeft(long leaseMillis, long expected) {
    var time = new ManualTicker();
    var operation =
        OperationDeadline.testing(time, OperationDeadline.FINAL_ADMISSION_MAX_MILLIS)
            .withWallLimit(WALL_CLOCK, WALL_MILLIS + leaseMillis);

    assertThat(operation.toSqlStatementTimeout()).isEqualTo(expected);
    time.advance(expected - 1);
    assertThat(operation.isExpired()).isFalse();
    time.advance(1);
    assertThat(operation.isExpired()).isTrue();
  }

  @Test
  void onlyFinalAdmissionStartsWithTheLongerCap() {
    assertThat(OperationDeadline.start(WALL_CLOCK, Long.MAX_VALUE).remainingNanos())
        .isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(5));
    assertThat(OperationDeadline.startFinalAdmission(WALL_CLOCK, Long.MAX_VALUE).remainingNanos())
        .isBetween(TimeUnit.SECONDS.toNanos(6), TimeUnit.SECONDS.toNanos(8));
    assertThat(
            OperationDeadline.startFinalAdmission(WALL_CLOCK, WALL_MILLIS + 6_000L)
                .remainingNanos())
        .isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(6));
  }

  @ParameterizedTest
  @CsvSource({"100,60,40,40", "4000,1600,0,500"})
  void wallSamplingConsumesOnlyItsOwnProjection(
      long incomingMillis, long sampleMillis, long conservativeMillis, long comparisonMillis) {
    var ticker = new ManualTicker();
    var incoming = Deadline.after(incomingMillis, TimeUnit.MILLISECONDS, ticker);
    var operation =
        OperationDeadline.testing(ticker)
            .withLimit(incoming)
            .withWallLimit(WALL_CLOCK, WALL_MILLIS + 4_000L);
    var clock = mock(Clock.class);
    when(clock.instant())
        .thenAnswer(ignored -> {
          ticker.advance(sampleMillis);
          return WALL_CLOCK.instant().plusMillis(3_500L);
        });
    var sample = operation.sampleWallProjection(clock);

    assertThat(
            Math.max(
                0L, sample.conservative().toGrpcDeadline().timeRemaining(TimeUnit.MILLISECONDS)))
        .isEqualTo(conservativeMillis);
    assertThat(sample.forTransportComparison().timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(comparisonMillis);
    if (incomingMillis == 100)
      assertThat(sample.conservative().toGrpcDeadline()).isSameAs(incoming);
    else assertThat(sample.conservative().isExpired()).isTrue();
  }

  @Test
  void preservesTheEarlierDeadlineOnTheSameTickerAndTranslatesAnotherTicker() {
    var time = new ManualTicker();
    var operation = OperationDeadline.testing(time);
    var exact = Deadline.after(600, TimeUnit.MILLISECONDS, time);
    time.advance(400);
    var bounded = operation.withLimit(exact);
    assertThat(bounded.toGrpcDeadline()).isSameAs(exact);
    assertThat(bounded.toSqlStatementTimeout()).isEqualTo(200L);

    var otherTime = new ManualTicker();
    var other = Deadline.after(100, TimeUnit.MILLISECONDS, otherTime);
    var translated = bounded.withLimit(other);
    assertThat(translated.toSqlStatementTimeout()).isEqualTo(100L);
    time.advance(100);
    assertThat(translated.isExpired()).isTrue();
    assertThat(bounded.isExpired()).isFalse();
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
            operation.toRedisCutoff(
                steppedClock,
                () -> {
                  time.advance(300);
                  return 75_000L;
                }))
        .isEqualTo(76_500L);
    assertThat(operation.toSqlStatementTimeout()).isEqualTo(1_500L);

    time.advance(1_500);
    assertThat(operation.isExpired()).isTrue();
    assertThatThrownBy(operation::toSqlStatementTimeout).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void redisProjectionUsesTheEarlierWallLimitAfterSampling() {
    var time = new ManualTicker();
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(WALL_CLOCK.instant());
    var operation = OperationDeadline.testing(time).withWallLimit(clock, WALL_MILLIS + 2_000);

    long cutoff =
        operation.toRedisCutoff(
            clock,
            () -> {
              when(clock.instant()).thenReturn(WALL_CLOCK.instant().plusMillis(1_750));
              time.advance(100);
              return 75_000L;
            });

    assertThat(cutoff).isEqualTo(75_250L);
    assertThat(operation.remainingNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(1_900));
  }

  @Test
  void redisProjectionKeepsTheEarlierWallLimitObservedBeforeSampling() {
    var time = new ManualTicker();
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(WALL_CLOCK.instant());
    var operation = OperationDeadline.testing(time).withWallLimit(clock, WALL_MILLIS + 4_000);
    when(clock.instant()).thenReturn(WALL_CLOCK.instant().plusMillis(3_500));

    long cutoff =
        operation.toRedisCutoff(
            clock,
            () -> {
              time.advance(100);
              when(clock.instant()).thenReturn(WALL_CLOCK.instant());
              return 75_000L;
            });

    assertThat(cutoff).isEqualTo(75_400L);
  }

  @Test
  void redisProjectionRefusesExpiredEvidenceWithMonotonicTimeRemaining() {
    var time = new ManualTicker();
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(WALL_CLOCK.instant());
    var operation = OperationDeadline.testing(time).withWallLimit(clock, WALL_MILLIS + 2_000);

    assertThatThrownBy(() ->
            operation.toRedisCutoff(
                clock,
                () -> {
                  when(clock.instant()).thenReturn(WALL_CLOCK.instant().plusMillis(2_000));
                  return 75_000L;
                }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(operation.isExpired()).isFalse();
  }

  @Test
  void forwardWallClockStepCannotExtendThePublishedExpiryOfAComposedDeadline() {
    var time = new ManualTicker();
    var fixedExpiry =
        OperationDeadline.testing(time).withWallLimit(WALL_CLOCK, WALL_MILLIS + 2_000);
    time.advance(200);
    var operation = OperationDeadline.testing(time).withLimit(fixedExpiry);
    var steppedClock = Clock.offset(WALL_CLOCK, Duration.ofMillis(1_000));

    assertThat(operation.toEpochCutoff(steppedClock)).isEqualTo(WALL_MILLIS + 2_000);
    assertThat(operation.toSqlStatementTimeout()).isEqualTo(1_800);
    assertThat(operation.isExpiredIncludingWallCutoff(steppedClock)).isFalse();
    var atExpiry = Clock.offset(WALL_CLOCK, Duration.ofMillis(2_000));
    assertThat(operation.isExpiredIncludingWallCutoff(atExpiry)).isTrue();
    assertThat(operation.isExpired()).isFalse();
    assertThatThrownBy(() -> operation.toEpochCutoff(atExpiry))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void wallLimitPreservesFractionalTimeAfterConservativeMonotonicSampling() {
    var time = new ManualTicker();
    Clock clock = mock(Clock.class);
    when(clock.instant())
        .thenAnswer(ignored -> {
          time.advanceNanos(20_000);
          return Instant.ofEpochMilli(WALL_MILLIS).plusNanos(900_000);
        });

    var deadline = OperationDeadline.testing(time).withWallLimit(clock, WALL_MILLIS + 1);

    assertThat(deadline.remainingNanos()).isEqualTo(80_000);
    time.advanceNanos(79_999);
    assertThat(deadline.isExpired()).isFalse();
    time.advanceNanos(1);
    assertThat(deadline.isExpired()).isTrue();
  }

  @Test
  void instantExpiryKeepsTheLastMicrosecondsWithinTheSameWallMillisecond() {
    var time = new ManualTicker();
    var expiry = WALL_CLOCK.instant().plusNanos(825_000);
    var clock = Clock.fixed(expiry.minusNanos(75_000), ZoneOffset.UTC);
    var deadline = OperationDeadline.testing(time).withWallLimit(clock, expiry);

    time.advanceNanos(74_999);
    assertThat(deadline.remainingNanos()).isEqualTo(1);
    assertThat(deadline.isExpired()).isFalse();
    time.advanceNanos(1);
    assertThat(deadline.isExpired()).isTrue();
  }

  @Test
  void extremeWallLimitsExpireOrKeepTheEarlierNativeCap() {
    var time = new ManualTicker();
    var operation = OperationDeadline.testing(time);
    assertThat(operation.withWallLimit(WALL_CLOCK, Long.MIN_VALUE).isExpired()).isTrue();
    var earlyWall = Clock.fixed(Instant.MIN, ZoneOffset.UTC);
    assertThat(operation.withWallLimit(earlyWall, Long.MAX_VALUE - 1).toGrpcDeadline())
        .isSameAs(operation.toGrpcDeadline());
    assertThat(operation.withWallLimit(earlyWall, Long.MAX_VALUE)).isSameAs(operation);

    var earlier = operation.withLimit(Deadline.after(300, TimeUnit.MILLISECONDS, time));
    assertThat(earlier.withWallLimit(earlyWall, Long.MAX_VALUE - 1).toGrpcDeadline())
        .isSameAs(earlier.toGrpcDeadline());
    assertThat(earlier.toSqlStatementTimeout()).isEqualTo(300L);
    assertThat(operation.toSqlStatementTimeout()).isEqualTo(OperationDeadline.MAX_MILLIS);
  }

  private static final class ManualTicker extends Deadline.Ticker {
    private long elapsedNanos;

    @Override
    public long nanoTime() {
      return elapsedNanos;
    }

    void advance(long millis) {
      advanceNanos(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    void advanceNanos(long nanos) {
      elapsedNanos += nanos;
    }
  }
}
