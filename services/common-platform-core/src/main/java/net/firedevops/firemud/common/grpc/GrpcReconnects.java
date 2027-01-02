package net.firedevops.firemud.common.grpc;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * gRPC waits longer after each failed connection, up to about two minutes, and has no setting for
 * it. After a long outage a player would be refused for all that time although the service is back.
 */
public final class GrpcReconnects {
  static final Duration MAX_WAIT = Duration.ofSeconds(3);

  private GrpcReconnects() {}

  /** Caps the reconnect backoff in TRANSIENT_FAILURE; it does not time out connection attempts. */
  public static ManagedChannel capWait(ManagedChannel channel) {
    return capWait(
        channel, CompletableFuture.delayedExecutor(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS));
  }

  static ManagedChannel capWait(ManagedChannel channel, Executor retryAfterWait) {
    watch(channel, retryAfterWait);
    return channel;
  }

  private static void watch(ManagedChannel channel, Executor retryAfterWait) {
    var state = channel.getState(false);
    if (state == ConnectivityState.SHUTDOWN) return;
    if (state == ConnectivityState.TRANSIENT_FAILURE) retryLater(channel, retryAfterWait);
    else channel.notifyWhenStateChanged(state, () -> watch(channel, retryAfterWait));
  }

  // The channel reports the failure once and stays in it through every later attempt.
  private static void retryLater(ManagedChannel channel, Executor retryAfterWait) {
    retryAfterWait.execute(
        () -> {
          if (channel.getState(false) == ConnectivityState.TRANSIENT_FAILURE)
            channel.resetConnectBackoff();
          watch(channel, retryAfterWait);
        });
  }
}
