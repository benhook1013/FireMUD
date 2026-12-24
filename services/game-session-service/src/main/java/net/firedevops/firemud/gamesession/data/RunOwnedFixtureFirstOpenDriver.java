package net.firedevops.firemud.gamesession.data;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import net.firedevops.firemud.gamesession.repository.InstalledIssuerCoordinationPublisher.CompletionAcknowledgementUnavailable;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Retries the canonical run-owned fixture until its first OPEN commits. Each run resumes from the
 * owners' retained state; a failure is logged and retried on the next tick.
 */
public final class RunOwnedFixtureFirstOpenDriver {
  private static final Logger LOG = LoggerFactory.getLogger(RunOwnedFixtureFirstOpenDriver.class);
  private static final long RETRY_INTERVAL_MS = 10_000L;

  private final RunOwnedFixtureFirstOpenCoordinator coordinator;
  private final AtomicBoolean opened = new AtomicBoolean();
  private final AtomicBoolean issuerOpened = new AtomicBoolean();
  private final Supplier<RunOwnedIssuerBootstrap> issuer;
  private RunOwnedIssuerBootstrap.QualifiedOpen pendingIssuerCompletion;

  public RunOwnedFixtureFirstOpenDriver(RunOwnedFixtureFirstOpenCoordinator coordinator) {
    this(coordinator, () -> null);
  }

  public RunOwnedFixtureFirstOpenDriver(
      RunOwnedFixtureFirstOpenCoordinator coordinator, Supplier<RunOwnedIssuerBootstrap> issuer) {
    this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    this.issuer = Objects.requireNonNull(issuer, "issuer");
  }

  @Scheduled(initialDelay = RETRY_INTERVAL_MS, fixedDelay = RETRY_INTERVAL_MS)
  public void openWhenReady() {
    if (opened.get()) {
      openIssuer();
      return;
    }
    try {
      var proof = coordinator.openFirstRealm();
      opened.set(true);
      LOG.info(
          "Run-owned fixture first OPEN committed (pointerVersion={})",
          proof.committedPointerVersion());
    } catch (RuntimeException notYet) {
      LOG.warn("Run-owned fixture first OPEN not complete yet: {}", notYet.toString());
    }
  }

  private synchronized void openIssuer() {
    if (issuerOpened.get()) return;
    try {
      if (pendingIssuerCompletion == null) {
        var bootstrap = issuer.get();
        if (bootstrap == null) return;
        pendingIssuerCompletion = bootstrap.ensureOpen();
      }
      pendingIssuerCompletion.witness();
      pendingIssuerCompletion = null;
      issuerOpened.set(true);
      LOG.info("Run-owned fixture issuer OPEN committed");
    } catch (CompletionAcknowledgementUnavailable ambiguous) {
      LOG.warn("Retrying the exact installed issuer completion acknowledgement");
    } catch (RuntimeException unavailable) {
      pendingIssuerCompletion = null;
      LOG.warn(
          "Run-owned fixture issuer OPEN unavailable (type={})",
          unavailable.getClass().getSimpleName());
    }
  }

  public boolean opened() {
    return opened.get();
  }
}
