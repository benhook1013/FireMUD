package net.firedevops.firemud.gamesession.repository;

import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import org.jooq.DSLContext;

/** Calls the package-private production boundary from the disposable PostgreSQL fixture. */
public final class FixtureBindingOpenBoundaryProbe {
  private FixtureBindingOpenBoundaryProbe() {}

  public static void requireCurrent(DSLContext transaction, CanonicalPlayableTarget expected) {
    CanonicalInitialAdmissionRepository.requireFixtureBindingCurrentOpen(transaction, expected);
  }
}
