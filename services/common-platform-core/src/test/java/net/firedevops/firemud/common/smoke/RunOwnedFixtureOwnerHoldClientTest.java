package net.firedevops.firemud.common.smoke;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class RunOwnedFixtureOwnerHoldClientTest {
  @Test
  void currentExchangeUsesTheShorterOfConfiguredAndRemainingTimeout() throws Exception {
    var configured = Duration.ofSeconds(10);
    assertThat(
            RunOwnedFixtureOwnerHoldClient.boundedCurrentTimeout(configured, Duration.ofNanos(3)))
        .isEqualTo(Duration.ofNanos(3));
    assertThat(
            RunOwnedFixtureOwnerHoldClient.boundedCurrentTimeout(
                configured, Duration.ofSeconds(20)))
        .isEqualTo(configured);
  }

  @Test
  void currentExchangeRefusesNonpositiveOrMissingRemainingBudget() {
    var configured = Duration.ofSeconds(10);
    for (Duration remaining : new Duration[] {null, Duration.ZERO, Duration.ofNanos(-1)}) {
      assertThatThrownBy(
              () -> RunOwnedFixtureOwnerHoldClient.boundedCurrentTimeout(configured, remaining))
          .isInstanceOf(IOException.class);
    }
  }
}
