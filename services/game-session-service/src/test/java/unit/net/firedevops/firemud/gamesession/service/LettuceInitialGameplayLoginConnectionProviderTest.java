package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import org.junit.jupiter.api.Test;

class LettuceInitialGameplayLoginConnectionProviderTest {
  @Test
  void perClientTrustReachesPinnedClientWithoutReenablingReconnect() {
    RedisURI uri = RedisURI.Builder.redis("redis-coord", 6379).withSsl(true).build();
    var sslOptions = SslOptions.builder().build();
    var client = PinnedRedisClient.create(uri, sslOptions);
    try {
      assertThat(client.getOptions().getSslOptions()).isSameAs(sslOptions);
      assertThat(client.getOptions().isAutoReconnect()).isFalse();
    } finally {
      client.shutdown();
    }
    try (var factory = mockStatic(PinnedRedisClient.class)) {
      var managed = mock(PinnedRedisClient.class);
      factory.when(() -> PinnedRedisClient.create(uri, sslOptions)).thenReturn(managed);
      new LettuceInitialGameplayLoginConnectionProvider(uri, sslOptions).close();
      factory.verify(() -> PinnedRedisClient.create(uri, sslOptions));
      verify(managed).shutdown();
    }
  }

  @Test
  void opensDedicatedBinaryConnectionAndOwnsClientLifecycle() {
    PinnedRedisClient client = mock(PinnedRedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = connection();
    RedisURI uri = RedisURI.Builder.redis("coordination.example.invalid").build();
    when(client.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    try (var factory = mockStatic(PinnedRedisClient.class)) {
      factory.when(() -> PinnedRedisClient.create(uri)).thenReturn(client);
      var provider = new LettuceInitialGameplayLoginConnectionProvider(uri);

      assertThat(provider.openPinnedConnection()).isSameAs(connection);

      provider.close();
      provider.close();
      verify(client, times(1)).shutdown();
      assertThatThrownBy(provider::openPinnedConnection)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("closed");
      verify(client, times(1)).connect(ByteArrayCodec.INSTANCE);
      factory.verify(() -> PinnedRedisClient.create(uri), times(1));
    }
  }

  @Test
  void pinnedClientDisablesReconnectBeforeAnyConnection() {
    RedisURI uri = RedisURI.Builder.redis("coordination.example.invalid").build();
    for (PinnedRedisClient client :
        List.of(PinnedRedisClient.create(uri), PinnedRedisClient.create())) {
      try {
        assertThat(client.getOptions().isAutoReconnect()).isFalse();
      } finally {
        client.shutdown();
      }
    }
  }

  @Test
  void disposesConnectionThatFinishesAfterConcurrentProviderClose() throws Exception {
    PinnedRedisClient client = mock(PinnedRedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = connection();
    RedisURI uri = RedisURI.Builder.redis("coordination.example.invalid").build();
    var connectStarted = new CountDownLatch(1);
    var finishConnect = new CountDownLatch(1);
    when(client.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(ignored -> {
          connectStarted.countDown();
          if (!finishConnect.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("test connection was not released");
          }
          return connection;
        });
    var executor = Executors.newSingleThreadExecutor();
    try (var factory = mockStatic(PinnedRedisClient.class)) {
      factory.when(() -> PinnedRedisClient.create(uri)).thenReturn(client);
      var provider = new LettuceInitialGameplayLoginConnectionProvider(uri);
      var opening = executor.submit(provider::openPinnedConnection);

      assertThat(connectStarted.await(5, TimeUnit.SECONDS)).isTrue();
      provider.close();
      finishConnect.countDown();

      assertThatThrownBy(() -> opening.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(IllegalStateException.class);
      verify(connection).close();
      provider.close();
      verify(client, times(1)).shutdown();
    } finally {
      finishConnect.countDown();
      executor.shutdownNow();
    }
  }

  @SuppressWarnings("unchecked")
  private static StatefulRedisConnection<byte[], byte[]> connection() {
    return mock(StatefulRedisConnection.class);
  }
}
