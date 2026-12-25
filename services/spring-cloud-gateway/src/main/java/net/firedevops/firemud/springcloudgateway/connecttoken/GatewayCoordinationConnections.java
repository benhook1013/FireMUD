package net.firedevops.firemud.springcloudgateway.connecttoken;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import java.util.Objects;

/** Gateway's own Coordination Redis client, separate from its rate-limit cache connection. */
public final class GatewayCoordinationConnections
    implements ConnectTokenReplayOwner.Connections, AutoCloseable {
  private final RedisClient client;

  public GatewayCoordinationConnections(RedisURI uri, SslOptions ssl) {
    client = RedisClient.create(Objects.requireNonNull(uri, "Coordination Redis URI required"));
    client.setOptions(ClientOptions.builder().autoReconnect(false).sslOptions(ssl).build());
  }

  @Override
  public StatefulRedisConnection<String, String> open() {
    return client.connect();
  }

  @Override
  public void close() {
    client.shutdown();
  }
}
