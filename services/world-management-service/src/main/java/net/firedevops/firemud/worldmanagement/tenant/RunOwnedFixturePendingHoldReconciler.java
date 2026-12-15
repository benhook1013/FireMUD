package net.firedevops.firemud.worldmanagement.tenant;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository.FixturePendingPage;
import org.springframework.scheduling.annotation.Scheduled;

/** Cycles bounded World fixture pages, leaving unconfirmed holds intact for the next pass. */
public final class RunOwnedFixturePendingHoldReconciler {
  private final Function<UUID, FixturePendingPage> readPage;
  private final Consumer<HoldIdentity> settle;
  private UUID after;

  public RunOwnedFixturePendingHoldReconciler(
      Function<UUID, FixturePendingPage> readPage, Consumer<HoldIdentity> settle) {
    this.readPage = Objects.requireNonNull(readPage);
    this.settle = Objects.requireNonNull(settle);
  }

  @Scheduled(fixedDelay = 5000)
  public void reconcile() {
    var page = readPage.apply(after);
    for (var hold : page.holds()) {
      try {
        settle.accept(hold);
      } catch (RuntimeException unavailableOrUnconfirmed) {
        // Uncertain observations cannot authorize a write; revisit on the next scan.
      }
    }
    after = page.nextAfter();
  }
}
