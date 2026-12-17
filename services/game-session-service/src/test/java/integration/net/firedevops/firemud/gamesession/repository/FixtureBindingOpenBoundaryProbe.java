package net.firedevops.firemud.gamesession.repository;

import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import org.jooq.DSLContext;

/** Calls the package-private production boundary from the disposable PostgreSQL fixture. */
public final class FixtureBindingOpenBoundaryProbe {
  private FixtureBindingOpenBoundaryProbe() {}

  public static java.util.function.Supplier<String> preparePublisher(
      DSLContext dsl, CanonicalPlayableTarget expected) {
    var publisher =
        CanonicalGameplayBindingInventoryRepositoryIntegrationTest
            .prepareExactFixtureBindingPublisher(dsl, expected);
    return () -> publisher.get().status().name();
  }

  public static void requireCurrent(DSLContext transaction, CanonicalPlayableTarget expected) {
    CanonicalInitialAdmissionRepository.requireFixtureBindingCurrentOpen(transaction, expected);
  }
}
