package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds Account's private listeners closed until its signer is ACTIVE. The signer can need this
 * process's own ordinary server and other services first, so waiting never blocks startup.
 */
final class AccountFirstWalkServing implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(AccountFirstWalkServing.class);
  private final AccountOrdinarySignerStarter.Handle signer;
  private final FirstWalkListeners listeners;
  private final ScheduledExecutorService watch =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("account-first-walk-signer-wait").daemon().factory());

  /** Takes ownership of both; {@link #close()} releases them. */
  AccountFirstWalkServing(
      AccountOrdinarySignerStarter.Handle signer, FirstWalkListeners listeners) {
    this.signer = Objects.requireNonNull(signer);
    this.listeners = Objects.requireNonNull(listeners);
    watch.scheduleWithFixedDelay(this::startOnceActive, 0, 1, TimeUnit.SECONDS);
  }

  private void startOnceActive() {
    try {
      if (!signer.active()) return;
    } catch (RuntimeException unavailable) {
      LOGGER.warn("Account first-walk signer state unavailable", unavailable);
      return;
    }
    // One bind attempt: a used port is a deployment fault, and health stays down.
    watch.shutdown();
    try {
      listeners.start();
      LOGGER.info("Account first-walk listeners started on {}", listeners.ports());
    } catch (IOException | RuntimeException failure) {
      LOGGER.error("Account first-walk listeners could not start", failure);
    }
  }

  boolean ready() {
    return listeners.running() && signer.active();
  }

  @Override
  public void close() throws IOException {
    watch.shutdownNow();
    try {
      listeners.close();
    } finally {
      signer.close();
    }
  }
}
