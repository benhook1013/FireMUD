package net.firedevops.firemud.gamesession.service;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Repeats LOGIN retirements that LOGOUT or a lost connection could not finish. It runs beside the
 * shared scheduler, so a slow Account never delays the game tick.
 */
public final class InitialGameplayLoginCleanupSweep {
  private static final Logger LOG = LoggerFactory.getLogger(InitialGameplayLoginCleanupSweep.class);

  private final IntSupplier resume;
  private final AtomicBoolean running = new AtomicBoolean();

  public InitialGameplayLoginCleanupSweep(IntSupplier resume) {
    this.resume = Objects.requireNonNull(resume, "resume");
  }

  @Scheduled(
      fixedDelayString = "${firemud.game-session.initial-gameplay-login.cleanup-sweep-ms:15000}")
  void start() {
    if (!running.compareAndSet(false, true)) return;
    Thread.ofVirtual().name("login-cleanup-sweep").start(this::run);
  }

  private void run() {
    try {
      int remaining = resume.getAsInt();
      if (remaining > 0) LOG.info("LOGIN cleanup sweep left work remaining={}", remaining);
    } catch (RuntimeException unavailable) {
      LOG.warn("LOGIN cleanup sweep is unavailable and will be repeated");
    } finally {
      running.set(false);
    }
  }
}
