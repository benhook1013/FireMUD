package net.firedevops.firemud.springcloudgateway.connecttoken;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceUnavailableException;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.UnknownKeyException;
import net.firedevops.firemud.common.security.MountedAccountPublicJwksSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps Account's public keys current and notices a replaced Coordination Redis without waiting for
 * a player. Neither being unavailable stops Gateway; browser admission just stays closed.
 */
public final class ConnectTokenAdmissionMonitor implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(ConnectTokenAdmissionMonitor.class);
  private static final Duration INTERVAL = Duration.ofSeconds(5);
  private static final Duration KEY_AGE = Duration.ofSeconds(30);

  private final MountedAccountPublicJwksSource source;
  private final ConnectTokenReplayOwner replay;
  private final Clock clock;
  private final ScheduledExecutorService executor;
  private volatile AccountPublicJwksCache keys;
  private volatile State state;
  private boolean keysReported;
  private boolean replayReported;

  public ConnectTokenAdmissionMonitor(
      MountedAccountPublicJwksSource source,
      ConnectTokenReplayOwner replay,
      MeterRegistry metrics,
      Clock clock) {
    this.source = Objects.requireNonNull(source, "Account public key source required");
    this.replay = Objects.requireNonNull(replay, "Replay owner required");
    this.clock = Objects.requireNonNull(clock, "clock");
    Gauge.builder(
            "gateway.connect_token.replay_quarantine_active",
            this,
            monitor -> monitor.state == State.QUARANTINED ? 1 : 0)
        .register(metrics);
    executor =
        Executors.newSingleThreadScheduledExecutor(task -> {
          Thread thread = new Thread(task, "gateway-connect-token-admission");
          thread.setDaemon(true);
          return thread;
        });
  }

  public void start() {
    executor.scheduleWithFixedDelay(this::refresh, 0L, INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
  }

  /** Account's current public key; null when this key id is not published. */
  public RSAPublicKey accountKey(String keyId) {
    var current = keys;
    if (current == null) throw new SourceUnavailableException();
    try {
      return current.keyFor(keyId);
    } catch (UnknownKeyException unknown) {
      return null;
    }
  }

  /** Whether a browser with a good token would be admitted now. */
  public boolean open() {
    var current = keys;
    return current != null && current.isUsable() && state == State.OPEN;
  }

  void refresh() {
    try {
      var current = keys;
      if (current == null) {
        current = new AccountPublicJwksCache(source, source.sourceIdentity(), clock, KEY_AGE);
        // Kept even if the first refresh fails: a rejected cache must stay rejected.
        keys = current;
      }
      current.refresh();
      keysReported = false;
    } catch (RuntimeException unavailable) {
      if (!keysReported) {
        LOG.warn(
            "Account public keys are unavailable for connect tokens type={}",
            unavailable.getClass().getSimpleName());
      }
      keysReported = true;
    }
    try {
      state = replay.observe().state();
      replayReported = false;
    } catch (RuntimeException unavailable) {
      state = null;
      if (!replayReported) LOG.warn("{}", unavailable.getMessage());
      replayReported = true;
    }
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }
}
