package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.accountservice.repository.AccountLoginGuardWitness.Guard;
import org.junit.jupiter.api.Test;

final class AccountLoginGuardWitnessTest {
  private static final Duration WINDOW = Duration.ofSeconds(360);
  private static final String RUN = "first run";
  // A monotonic clock may start anywhere and wrap.
  private final AtomicLong ticker = new AtomicLong(Long.MAX_VALUE - 5);
  private final AccountLoginGuardWitness witness =
      new AccountLoginGuardWitness(WINDOW.toSeconds(), 2, ticker::get);
  private final Guard first = guard();
  private final Guard second = guard();

  @Test
  void theWholeWindowMustPassAfterTheFirstCommittedRead() {
    // Asking alone, as a read that is rolled back does, starts nothing.
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
    pass(WINDOW);
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
    witness.start(first, RUN);
    pass(Duration.ofSeconds(359));
    // A later read doesn't move the start.
    witness.start(first, RUN);
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
    pass(Duration.ofSeconds(1));
    assertThat(witness.windowElapsed(first, RUN)).isTrue();
  }

  @Test
  void anotherDatabaseRunForgetsEveryWait() {
    witness.start(first, RUN);
    witness.start(second, RUN);
    pass(WINDOW);
    assertThat(witness.windowElapsed(first, "restarted")).isFalse();
    // Going back to the earlier run does not bring any wait back.
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
    assertThat(witness.windowElapsed(second, RUN)).isFalse();
    witness.start(first, "restarted");
    witness.start(second, RUN);
    pass(WINDOW);
    assertThat(witness.windowElapsed(second, RUN)).isTrue();
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
  }

  @Test
  void anotherGuardOfTheSameRequestStartsItsOwnWait() {
    witness.start(first, RUN);
    pass(WINDOW);
    for (var other :
        new Guard[] {
          new Guard(first.requestId(), UUID.randomUUID(), first.digest(), first.observedAt()),
          new Guard(first.requestId(), first.operationId(), "other", first.observedAt()),
          new Guard(first.requestId(), first.operationId(), first.digest(), "1.000001")
        }) {
      assertThat(witness.windowElapsed(other, RUN)).isFalse();
      witness.start(other, RUN);
      assertThat(witness.windowElapsed(other, RUN)).isFalse();
    }
    // The first guard returned, but this process did not see it all the time.
    assertThat(witness.windowElapsed(first, RUN)).isFalse();
  }

  @Test
  void aFullWitnessKeepsRetriedGuardsAndReplacesOnlyIdleOnes() {
    var late = guard();
    witness.start(first, RUN);
    witness.start(second, RUN);
    witness.start(late, RUN);
    pass(WINDOW);
    // Both early guards kept their place, and the late one was never witnessed.
    assertThat(witness.windowElapsed(first, RUN)).isTrue();
    assertThat(witness.windowElapsed(late, RUN)).isFalse();
    pass(Duration.ofHours(1).minus(WINDOW));
    witness.start(late, RUN);
    pass(WINDOW);
    assertThat(witness.windowElapsed(late, RUN)).isTrue();
    assertThat(witness.windowElapsed(first, RUN)).isTrue();
    assertThat(witness.windowElapsed(second, RUN)).isFalse();
  }

  @Test
  void aFinishedGuardFreesItsPlace() {
    witness.start(first, RUN);
    witness.start(second, RUN);
    witness.forget(first.requestId());
    var next = guard();
    witness.start(next, RUN);
    pass(WINDOW);
    assertThat(witness.windowElapsed(next, RUN)).isTrue();
    assertThat(witness.windowElapsed(second, RUN)).isTrue();
  }

  private static Guard guard() {
    return new Guard(UUID.randomUUID(), UUID.randomUUID(), "digest", "1.000000");
  }

  private void pass(Duration time) {
    ticker.addAndGet(time.toNanos());
  }
}
