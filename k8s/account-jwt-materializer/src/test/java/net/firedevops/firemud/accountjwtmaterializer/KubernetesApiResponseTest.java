package net.firedevops.firemud.accountjwtmaterializer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class KubernetesApiResponseTest {
  @Test
  void completeBodyWithinTheElapsedBudgetIsReturned() throws Exception {
    var body = new KubernetesApi.BoundedBodySubscriber(8);
    body.onSubscribe(new TestSubscription());
    body.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2})));
    body.onComplete();

    assertArrayEquals(
        new byte[] {1, 2},
        KubernetesApi.awaitCompleteResponse(body.getBody().toCompletableFuture(), 10, () -> 9));
  }

  @Test
  void completedBodyIsRejectedIfCompletionUsesTheRemainingBudget() {
    var body = new KubernetesApi.BoundedBodySubscriber(8);
    var subscription = new TestSubscription();
    body.onSubscribe(subscription);
    body.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2})));
    body.onComplete();
    var result = body.getBody().toCompletableFuture();
    var clock = new AtomicLong(9);

    assertThrows(
        TimeoutException.class,
        () -> KubernetesApi.awaitCompleteResponse(result, 10, clock::getAndIncrement));
    body.abort();

    assertTrue(subscription.cancelled);
    assertArrayEquals(new byte[] {0, 0}, result.join());
  }

  @Test
  void normalInProgressBodyDoesNotOutliveTheRemainingWait() {
    var body = new KubernetesApi.BoundedBodySubscriber(8);
    var subscription = new TestSubscription();
    body.onSubscribe(subscription);
    body.onNext(List.of(ByteBuffer.wrap(new byte[] {1})));
    var result = body.getBody().toCompletableFuture();

    assertThrows(
        TimeoutException.class, () -> KubernetesApi.awaitCompleteResponse(result, 10, () -> 9));
    body.abort();

    assertTrue(subscription.cancelled);
    assertTrue(result.isCompletedExceptionally());
  }

  private static final class TestSubscription implements Flow.Subscription {
    private boolean cancelled;

    @Override
    public void request(long count) {}

    @Override
    public void cancel() {
      cancelled = true;
    }
  }
}
