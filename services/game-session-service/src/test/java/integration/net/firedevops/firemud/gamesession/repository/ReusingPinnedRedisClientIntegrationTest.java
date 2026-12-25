package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.lettuce.core.KillArgs;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import net.firedevops.firemud.test.TestContainerImages;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

@SuppressWarnings("resource")
class ReusingPinnedRedisClientIntegrationTest {
  private static final byte[] KEY = "reused".getBytes(StandardCharsets.UTF_8);
  private static GenericContainer<?> redis;
  private RedisURI uri;
  private ReusingPinnedRedisClient client;

  @BeforeAll
  static void start() {
    assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is required");
    redis = new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);
    redis.start();
  }

  @AfterAll
  static void stop() {
    if (redis != null) redis.stop();
  }

  @BeforeEach
  void open() {
    uri = uri();
    client = new ReusingPinnedRedisClient(uri, SslOptions.builder().build());
  }

  @AfterEach
  void close() {
    if (client != null) client.shutdown();
  }

  @Test
  void aClosedConnectionServesTheNextCallerAndIsDeadToTheFirst() throws Exception {
    var first = client.connect(ByteArrayCodec.INSTANCE);
    var second = client.connect(ByteArrayCodec.INSTANCE);
    long received = received(second);
    var late = first.async();
    first.close();
    first.close();
    assertThat(first.isOpen()).isFalse();

    var bounded = RedisURI.builder(uri).withTimeout(Duration.ofMillis(700)).build();
    var next = client.connectAsync(ByteArrayCodec.INSTANCE, bounded).get();
    assertThat(received(next)).isEqualTo(received);
    assertThat(next.getTimeout()).isEqualTo(Duration.ofMillis(700));
    assertThat(next.isOpen()).isTrue();
    assertThat(late.set(KEY, KEY).toCompletableFuture())
        .failsWithin(Duration.ofSeconds(1))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RedisException.class);
    assertThatThrownBy(() -> first.sync().set(KEY, KEY)).isInstanceOf(RedisException.class);
    assertThat(next.sync().get(KEY)).isNull();
    first.close();
    assertThat(next.sync().ping()).isEqualTo("PONG");
  }

  @Test
  void aConnectionWithAnOutstandingCommandIsClosedForReal() throws Exception {
    var watcher = client.connect(ByteArrayCodec.INSTANCE);
    var first = client.connect(ByteArrayCodec.INSTANCE);
    long received = received(watcher);
    first.async().blpop(30, KEY);
    first.closeAsync().get();
    var next = client.connect(ByteArrayCodec.INSTANCE);
    assertThat(received(watcher)).isEqualTo(received + 1);
    assertThat(next.sync().lpush(KEY, KEY)).isEqualTo(1);
    assertThat(next.sync().del(KEY)).isEqualTo(1);
  }

  @Test
  void changedConnectionStateIsNeverHandedOn() {
    var watcher = client.connect(ByteArrayCodec.INSTANCE);
    var first = client.connect(ByteArrayCodec.INSTANCE);
    long received = received(watcher);
    first.sync().watch(KEY);
    first.close();
    client.connect(ByteArrayCodec.INSTANCE);
    assertThat(received(watcher)).isEqualTo(received + 1);
  }

  @Test
  void aConnectionTheServerDroppedIsNotHandedOn() {
    var watcher = client.connect(ByteArrayCodec.INSTANCE);
    client.connect(ByteArrayCodec.INSTANCE).close();
    long received = received(watcher);
    watcher.sync().clientKill(KillArgs.Builder.typeNormal().skipme());
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .ignoreExceptions()
        .untilAsserted(() -> {
          try (var next = client.connect(ByteArrayCodec.INSTANCE)) {
            assertThat(received(next)).isGreaterThan(received);
          }
        });
  }

  @Test
  void onlyAFewIdleConnectionsAreKeptAndOnlyForTheConfiguredDatabase() {
    var watcher = client.connect(ByteArrayCodec.INSTANCE);
    var opened = new ArrayList<StatefulRedisConnection<byte[], byte[]>>();
    for (int index = 0; index < 6; index++) opened.add(client.connect(ByteArrayCodec.INSTANCE));
    long received = received(watcher);
    opened.forEach(StatefulRedisConnection::close);
    var otherDatabase = RedisURI.builder(uri).withDatabase(1).build();
    client.connect(ByteArrayCodec.INSTANCE, otherDatabase).close();
    assertThat(received(watcher)).isEqualTo(received + 1);
    for (int index = 0; index < 6; index++) client.connect(ByteArrayCodec.INSTANCE);
    assertThat(received(watcher)).isEqualTo(received + 3);
  }

  /** How many connections the server has ever accepted. */
  private static long received(StatefulRedisConnection<byte[], byte[]> connection) {
    return connection
        .sync()
        .info("stats")
        .lines()
        .filter(line -> line.startsWith("total_connections_received:"))
        .mapToLong(line -> Long.parseLong(line.substring(line.indexOf(':') + 1).strip()))
        .findFirst()
        .orElseThrow();
  }

  private static RedisURI uri() {
    return RedisURI.Builder.redis(redis.getHost(), redis.getMappedPort(6379))
        .withTimeout(Duration.ofSeconds(2))
        .build();
  }
}
