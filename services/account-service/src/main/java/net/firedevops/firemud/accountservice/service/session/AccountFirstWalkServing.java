package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds Account's private listeners closed until its signer is ACTIVE. The signer can need this
 * process's own ordinary server and other services first, so waiting never blocks startup.
 */
final class AccountFirstWalkServing implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(AccountFirstWalkServing.class);
  private final BooleanSupplier signerActive;
  private final FirstWalkListeners listeners;
  private final ScheduledExecutorService watch =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("account-first-walk-signer-wait").daemon().factory());

  /** Takes ownership of the listeners; {@link #close()} releases them. */
  AccountFirstWalkServing(BooleanSupplier signerActive, FirstWalkListeners listeners) {
    this.signerActive = Objects.requireNonNull(signerActive);
    this.listeners = Objects.requireNonNull(listeners);
    watch.scheduleWithFixedDelay(this::startOnceActive, 0, 1, TimeUnit.SECONDS);
  }

  private void startOnceActive() {
    if (!active()) return;
    // One bind attempt: a used port is a deployment fault, and health stays down.
    watch.shutdown();
    try {
      listeners.start();
      LOGGER.info("Account first-walk listeners started on {}", listeners.ports());
    } catch (IOException | RuntimeException failure) {
      LOGGER.error("Account first-walk listeners could not start", failure);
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
