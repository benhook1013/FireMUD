package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository.FixturePendingPage;
import org.junit.jupiter.api.Test;

class RunOwnedFixturePendingHoldReconcilerTest {
  @Test
  void advancesPastFilteredPageAndWrapsAtExhaustion() {
    var cursor = UUID.randomUUID();
    var reads = new ArrayList<UUID>();
    var reconciler =
        new RunOwnedFixturePendingHoldReconciler(
            after -> {
              reads.add(after);
              return new FixturePendingPage(List.of(), after == null ? cursor : null);
            },
            unused -> {
              throw new AssertionError("A filtered or empty page cannot select a hold");
            });

    reconciler.reconcile();
    reconciler.reconcile();
    reconciler.reconcile();

    assertThat(reads).containsExactly(null, cursor, null);
  }
}
