package net.firedevops.firemud.accountservice.service.session;

import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Objects;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;

/**
 * Reads whether Gateway can currently prove that a connect token is used once. Account never writes
 * this record; without {@code OPEN} it issues no token.
 */
final class AccountConnectTokenReplayReadiness {
  private final AccountCoordinationPinnedConnectionProvider connections;

  AccountConnectTokenReplayReadiness(AccountCoordinationPinnedConnectionProvider connections) {
    this.connections = Objects.requireNonNull(connections, "Coordination connections required");
  }

  /** The fence every token issued now must carry. */
  long requireOpenFence() {
    final Readiness readiness;
    try (StatefulRedisConnection<byte[], byte[]> connection = connections.openPinnedConnection()) {
      var hash = new HashMap<String, String>();
      connection
          .sync()
          .hgetall(
              GatewayConnectTokenReplayContract.READINESS_KEY.getBytes(StandardCharsets.US_ASCII))
          .forEach((field, value) ->
              hash.put(
                  new String(field, StandardCharsets.UTF_8),
                  new String(value, StandardCharsets.UTF_8)));
      readiness = Readiness.parse(hash);
    } catch (RuntimeException unavailable) {
      throw closed(unavailable);
    }
    if (readiness.state() != State.OPEN) throw closed(null);
    return readiness.replayAdmissionFence();
  }

  private static AuthenticationException closed(RuntimeException cause) {
    return new AuthenticationException(
        "CONNECT_REPLAY_PROTECTION_UNAVAILABLE",
        "Browser connections are not open yet; retry later",
        cause);
  }
}
