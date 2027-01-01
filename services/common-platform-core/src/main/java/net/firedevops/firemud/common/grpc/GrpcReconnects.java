package net.firedevops.firemud.common.grpc;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * gRPC waits longer after each failed connection, up to about two minutes, and has no setting for
 * it. After a long outage a player would be refused for all that time although the service is back.
 */
public final class GrpcReconnects {
  static final Duration MAX_WAIT = Duration.ofSeconds(3);

  private GrpcReconnects() {}

  /** Tries the connection again at least every three seconds until it works or is shut down. */
  public static ManagedChannel capWait(ManagedChannel channel) {
    watch(channel);
    return channel;
  }

  private static void watch(ManagedChannel channel) {
    var state = channel.getState(false);
    if (state == ConnectivityState.SHUTDOWN) return;
    if (state == ConnectivityState.TRANSIENT_FAILURE) retryLater(channel);
    else channel.notifyWhenStateChanged(state, () -> watch(channel));
  }

  // The channel reports the failure once and stays in it through every later attempt.
  private static void retryLater(ManagedChannel channel) {
    CompletableFuture.delayedExecutor(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .execute(() -> {
          if (channel.getState(false) == ConnectivityState.TRANSIENT_FAILURE)
            channel.resetConnectBackoff();
          watch(channel);
        });
  }
}
