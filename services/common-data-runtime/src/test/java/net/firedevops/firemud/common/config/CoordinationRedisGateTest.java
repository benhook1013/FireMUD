package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Properties;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class CoordinationRedisGateTest {
  private final RedisProperties properties = new RedisProperties();

  @Test
  void aRestartCannotAppearToSeparateTheRoles() {
    var gate = gateWithBothRoles();
    assertThatThrownBy(() -> gate.confirm(samples("old", "new", "new")))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageContaining("changed during role confirmation");

    // A subsequent stable retry distinguishes an actual shared process.
    assertThatThrownBy(() -> gate.confirm(samples("new", "new", "new")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("reach the same Redis process");
    assertThatCode(() -> gate.confirm(samples("new", "separate", "new")))
        .doesNotThrowAnyException();
  }

  @Test
  void apparentlyEqualRolesWithMovingCoordinationAreNotAFatalCollision() {
    var gate = gateWithBothRoles();
    assertThatThrownBy(() -> gate.confirm(samples("old", "old", "new")))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessageContaining("changed during role confirmation");
  }

  @Test
  void recheckMustStillProveNoEviction() {
    var gate = gateWithBothRoles();
    var reads =
        new ArrayDeque<>(
            List.of(
                info("coord", "noeviction"),
                info("cache", "allkeys-lru"),
                info("coord", "allkeys-lru")));
    assertThatThrownBy(() -> gate.confirm(role -> reads.removeFirst()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("may evict keys");
    assertThat(reads).isEmpty();
  }

  @Test
  void noCacheOrExplicitEphemeralSharingRequiresOnlyCoordinationPolicy() {
    properties.getCoord().setHost("coord.invalid");
    var gate = new CoordinationRedisGate(properties, null);
    assertThatCode(() ->
            gate.confirm(role -> {
              assertThat(role).isSameAs(properties.getCoord());
              return info("coord", "noeviction");
            }))
        .doesNotThrowAnyException();
    properties.getCache().setHost("cache.invalid");
    properties.setEphemeralTestSharedEndpoint(true);
    assertThatCode(() ->
            gate.confirm(role -> {
              assertThat(role).isSameAs(properties.getCoord());
              return info("coord", "noeviction");
            }))
        .doesNotThrowAnyException();
  }

  private CoordinationRedisGate gateWithBothRoles() {
    properties.getCoord().setHost("coord.invalid");
    properties.getCache().setHost("cache.invalid");
    return new CoordinationRedisGate(properties, null);
  }

  private Function<RedisProperties.Role, Properties> samples(
      String first, String cache, String last) {
    var roles =
        new ArrayDeque<>(
            List.of(properties.getCoord(), properties.getCache(), properties.getCoord()));
    var reads =
        new ArrayDeque<>(
            List.of(
                info(first, "noeviction"), info(cache, "allkeys-lru"), info(last, "noeviction")));
    return role -> {
      assertThat(role).isSameAs(roles.removeFirst());
      return reads.removeFirst();
    };
  }

  private static Properties info(String runId, String policy) {
    var value = new Properties();
    value.setProperty("run_id", runId);
    value.setProperty("maxmemory_policy", policy);
    return value;
  }
}
