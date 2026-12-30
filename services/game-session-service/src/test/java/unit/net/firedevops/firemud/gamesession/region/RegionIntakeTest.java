package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import org.junit.jupiter.api.Test;

class RegionIntakeTest {
  @Test
  void noConnectionForLocalMissOrOverloadAndPartialGroupsAreFlushed() throws Exception {
    var calls = new AtomicInteger();
    var clock = new AtomicLong();
    try (var executor = Executors.newSingleThreadScheduledExecutor()) {
      var intake =
          new RegionIntake(
              c -> c.getFrontEndGeneration() == 1,
              group -> {
                calls.incrementAndGet();
                return java.util.Collections.nCopies(group.size(), Optional.empty());
              },
              executor,
              2,
              8,
              Duration.ofMillis(2),
              clock::get);
      var first = Input.move(FIRST, 1000);
      var second = Input.move(SECOND, 1000);
      assertThatThrownBy(() ->
              intake
                  .submit(
                      List.of(Input.move(FIRST.toBuilder().setFrontEndGeneration(2).build(), 1000)))
                  .join())
          .hasCauseInstanceOf(RejectedExecutionException.class);
      assertThatThrownBy(() -> intake.submit(List.of(second, first)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(calls).hasValue(0);
      assertThat(intake.submit(List.of(first, second)).get(2, TimeUnit.SECONDS)).hasSize(2);
      assertThatThrownBy(() -> intake.submit(List.of(first)).join())
          .hasCauseInstanceOf(RejectedExecutionException.class);
      assertThat(calls).hasValue(1);
      clock.set(TimeUnit.SECONDS.toNanos(1));
      assertThat(intake.submit(List.of(first)).get(2, TimeUnit.SECONDS))
          .containsExactly(Optional.empty());
      assertThat(calls).hasValue(2);
    }
  }

  @Test
  void coalescesConsecutiveArrivalsAndPreservesReplyBoundaries() throws Exception {
    var calls = new AtomicInteger();
    try (var executor = Executors.newSingleThreadScheduledExecutor()) {
      var intake =
          new RegionIntake(
              c -> true,
              group -> {
                calls.incrementAndGet();
                assertThat(group).hasSize(2);
                return List.of(Optional.empty(), Optional.empty());
              },
              executor,
              2,
              2,
              Duration.ofMillis(100),
              System::nanoTime);
      // Keep the single executor occupied until both submissions have returned. The timer
      // may expire in the meantime, but it cannot flush a one-item group prematurely.
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var blocked =
          executor.submit(() -> {
            ready.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return null;
          });
      try {
        assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
        var a = intake.submit(List.of(Input.move(FIRST, 1000)));
        var b = intake.submit(List.of(Input.move(SECOND, 1000)));
        release.countDown();
        blocked.get(2, TimeUnit.SECONDS);
        assertThat(a.get(2, TimeUnit.SECONDS)).hasSize(1);
        assertThat(b.get(2, TimeUnit.SECONDS)).hasSize(1);
        assertThat(calls).hasValue(1);
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void invalidEncodingCannotRollBackAnotherHoldersFlush() {
    var malformed =
        FIRST.toBuilder()
            .setNormalizedRequest(com.google.protobuf.ByteString.copyFromUtf8("v1: "))
            .build();
    assertThatThrownBy(() -> Input.move(malformed, 1000))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void manifestRoundTripsIncludingSparseOrdinalsAndRejectsCorruption() {
    for (var batch : List.of(BATCH, SUBSET)) {
      var bytes = MoveBatchContract.manifest(batch);
      var digest = HexFormat.of().parseHex(batch.getDigest().substring(7));
      var decoded = MoveManifest.read(bytes, digest);
      assertThat(MoveBatchContract.manifest(decoded)).containsExactly(bytes);
      assertThat(decoded.getDigest()).isEqualTo(batch.getDigest());
      bytes[bytes.length - 1] ^= 1;
      assertThatThrownBy(() -> MoveManifest.read(bytes, digest))
          .isInstanceOf(IllegalStateException.class);
    }
  }
}
