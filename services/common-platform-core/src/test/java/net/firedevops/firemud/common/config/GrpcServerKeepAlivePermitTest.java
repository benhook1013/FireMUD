package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class GrpcServerKeepAlivePermitTest {

  @Test
  void honorsStricterOperatorKeepAliveSettings() {
    assertPermits(Duration.ofMinutes(5), false, Duration.ofMinutes(5));
  }

  @Test
  void preservesTheExplicitPlatformSettings() {
    assertPermits(Duration.ofSeconds(30), true, Duration.ofSeconds(30));
  }

  @Test
  void leavesTransportPermitTimeAloneWhenUnset() {
    assertPermits(null, false, null);
  }

  private static void assertPermits(
      Duration configuredTime, boolean configuredWithoutCalls, Duration expectedTime) {
    var times = new ArrayList<Duration>();
    var idle = new ArrayList<Boolean>();
    CommonGrpcRequestBoundsAutoConfiguration.applyKeepAlivePermits(
        configuredTime,
        configuredWithoutCalls,
        (value, unit) -> times.add(Duration.ofNanos(unit.toNanos(value))),
        idle::add);
    if (expectedTime == null) {
      assertThat(times).isEmpty();
    } else {
      assertThat(times).containsExactly(expectedTime);
    }
    assertThat(idle).containsExactly(configuredWithoutCalls);
  }
}
