package net.firedevops.firemud.gamesession.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import org.junit.jupiter.api.Test;

class InstalledFixtureOriginalNewCandidateTest {
  @Test
  void retriesUnacknowledgedBridgeButNeverRepeatsItAfterFinalFailure() {
    var attempt = InstalledFixtureOriginalNewCandidate.Attempt.create();
    var installation = mock(Installation.class);
    var otherInstallation = mock(Installation.class);
    AtomicInteger acquisitions = new AtomicInteger();
    Runnable completedBridge =
        () -> {
          if (acquisitions.incrementAndGet() > 2) {
            throw new IllegalStateException("Provisional bridge cannot run after FINAL");
          }
        };

    assertSame(installation, attempt.regionInstallation(() -> installation));
    assertThrows(
        IllegalStateException.class,
        () ->
            attempt.bridgeRegionInstallation(
                installation,
                () -> {
                  acquisitions.incrementAndGet();
                  throw new IllegalStateException("Bridge acknowledgement lost");
                }));
    attempt.bridgeRegionInstallation(installation, completedBridge);
    assertEquals(2, acquisitions.get());

    // Simulate an outer FINAL call that commits but loses Account confirmation.
    // The original attempt keeps its private grant even though no result returned.
    assertSame(
        installation,
        attempt.regionInstallation(
            () -> {
              throw new AssertionError("Reacquiring the original grant is not recovery");
            }));
    attempt.bridgeRegionInstallation(installation, completedBridge);
    assertEquals(2, acquisitions.get());

    assertThrows(
        IllegalStateException.class,
        () -> attempt.bridgeRegionInstallation(otherInstallation, completedBridge));
    assertEquals(2, acquisitions.get());

    var fresh = InstalledFixtureOriginalNewCandidate.Attempt.create();
    assertSame(otherInstallation, fresh.regionInstallation(() -> otherInstallation));
    AtomicInteger otherBridges = new AtomicInteger();
    fresh.bridgeRegionInstallation(otherInstallation, otherBridges::incrementAndGet);
    assertEquals(1, otherBridges.get());
  }
}
