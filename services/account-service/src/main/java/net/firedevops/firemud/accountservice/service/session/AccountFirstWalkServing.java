package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds Account's private listeners closed until its signer is ACTIVE. The signer can need this
 * process's own ordinary server and other services first, so waiting never blocks startup.
 */
final class AccountFirstWalkServing implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(AccountFirstWalkServing.class);
  private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(15);
  private final BooleanSupplier signerActive;
  private final FirstWalkListeners listeners;
  private final UnaryOperator<UUID> expired;
  private final Duration sweepInterval;
  private UUID after = new UUID(0L, 0L);
  private final ScheduledExecutorService watch =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("account-first-walk-signer-wait").daemon().factory());

  /**
   * Takes ownership of the listeners; {@link #close()} releases them.
   *
   * @param expired settles one page of expired holds after the given operation, returning the next
   */
  AccountFirstWalkServing(
      BooleanSupplier signerActive, FirstWalkListeners listeners, UnaryOperator<UUID> expired) {
    this(signerActive, listeners, expired, SWEEP_INTERVAL);
  }

  AccountFirstWalkServing(
      BooleanSupplier signerActive,
      FirstWalkListeners listeners,
      UnaryOperator<UUID> expired,
      Duration sweepInterval) {
    this.sweepInterval = Objects.requireNonNull(sweepInterval);
    this.signerActive = Objects.requireNonNull(signerActive);
    this.listeners = Objects.requireNonNull(listeners);
    this.expired = Objects.requireNonNull(expired);
    watch.execute(this::startOnceActive);
  }

  private void startOnceActive() {
    if (!active()) {
      watch.schedule(this::startOnceActive, 1, TimeUnit.SECONDS);
      return;
    }
    // One bind attempt: a used port is a deployment fault, and health stays down.
    try {
      listeners.start();
      LOGGER.info("Account first-walk listeners started on {}", listeners.ports());
    } catch (IOException | RuntimeException failure) {
      LOGGER.error("Account first-walk listeners could not start", failure);
      return;
    }
    // A target settles through these listeners, so expired holds are swept only once they serve.
    watch.scheduleWithFixedDelay(
        this::settleExpired, 0, sweepInterval.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void settleExpired() {
    try {
      after = expired.apply(after);
    } catch (RuntimeException unavailable) {
      LOGGER.warn("Expired operation sweep is unavailable and will be repeated", unavailable);
    }
  }

  private boolean active() {
    try {
      return signerActive.getAsBoolean();
    } catch (RuntimeException unavailable) {
      LOGGER.warn("Account first-walk signer state unavailable", unavailable);
      return false;
    }
  }

  boolean ready() {
    return listeners.running() && active();
  }

  @Override
  public void close() throws IOException {
    watch.shutdownNow();
    listeners.close();
  }
}
