package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

class RedisRoleUpProbeLifecycleTest {
  @Test
  void restartedProbeRejectsPreviousRunCompletionUntilItsOwnSampleSucceeds() throws Exception {
    var factory = mock(RedisConnectionFactory.class);
    var previous = mock(RedisConnection.class);
    var fresh = mock(RedisConnection.class);
    var previousClosing = new CountDownLatch(1);
    var freshEntered = new CountDownLatch(1);
    var finishPrevious = new CompletableFuture<Void>();
    var finishFresh = new CompletableFuture<Void>();
    when(factory.getConnection()).thenReturn(previous, fresh);
    when(previous.ping()).thenReturn("PONG");
    doAnswer(
            invocation -> {
              previousClosing.countDown();
              // Simulate an I/O completion that does not observe the task's interrupt.
              finishPrevious.orTimeout(5, TimeUnit.SECONDS).join();
              return null;
            })
        .when(previous)
        .close();
    when(fresh.ping())
        .thenAnswer(invocation -> {
          freshEntered.countDown();
          finishFresh.orTimeout(5, TimeUnit.SECONDS).join();
          return "PONG";
        });

    var probe = new RedisRoleUpProbe("cache", factory, () -> 0L);
    try {
      probe.start();
      assertThat(previousClosing.await(2, TimeUnit.SECONDS)).isTrue();
      probe.stop();
      probe.start();
      assertThat(probe.value()).isZero();

      finishPrevious.complete(null);
      // The same single worker cannot enter the new refresh until the old one has returned.
      assertThat(freshEntered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(finishPrevious.isCompletedExceptionally()).isFalse();
      assertThat(probe.value()).as("the previous lifecycle's completion").isZero();

      finishFresh.complete(null);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (probe.value() == 0.0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertThat(probe.value()).isEqualTo(1.0);
    } finally {
      finishPrevious.complete(null);
      finishFresh.complete(null);
      probe.destroy();
    }
  }
}
