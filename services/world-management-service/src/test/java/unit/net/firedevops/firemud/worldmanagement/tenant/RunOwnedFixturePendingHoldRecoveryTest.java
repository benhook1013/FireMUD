package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.Request;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository.FixturePendingPage;
import org.junit.jupiter.api.Test;

class RunOwnedFixturePendingHoldRecoveryTest {
  @Test
  void settlesSiblingAfterOwnerInterruptionAndRetriesFailedHoldAfterWrap() {
    var first = fixtureHold("first-open-1", "11111111-1111-4111-8111-111111111111");
    var second = fixtureHold("first-open-2", "22222222-2222-4222-8222-222222222222");
    var pending = new LinkedHashSet<>(List.of(first, second));
    var reads = new ArrayList<UUID>();
    var attempts = new ArrayList<HoldIdentity>();
    var settled = new ArrayList<HoldIdentity>();
    var reconciler =
        new RunOwnedFixturePendingHoldReconciler(
            after -> {
              reads.add(after);
              if (after != null) {
                return new FixturePendingPage(List.of(), null);
              }
              return new FixturePendingPage(
                  List.copyOf(pending), reads.size() == 1 ? second.holdId() : null);
            },
            hold -> {
              attempts.add(hold);
              if (attempts.size() == 1) {
                throw new IllegalStateException("Owner result temporarily unavailable");
              }
              pending.remove(hold);
              settled.add(hold);
            });

    reconciler.reconcile();
    assertThat(attempts).containsExactly(first, second);
    assertThat(settled).containsExactly(second);
    assertThat(pending).containsExactly(first);

    reconciler.reconcile();
    assertThat(attempts).containsExactly(first, second);

    reconciler.reconcile();
    assertThat(reads).containsExactly(null, second.holdId(), null);
    assertThat(attempts).containsExactly(first, second, first);
    assertThat(settled).containsExactly(second, first);
    assertThat(pending).isEmpty();
  }

  private static HoldIdentity fixtureHold(String requestId, String holdId) {
    return new HoldIdentity(
        new Request(
            "dev",
            UUID.randomUUID(),
            "fixture-world",
            UUID.randomUUID(),
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            UUID.randomUUID(),
            1L,
            requestId,
            "a".repeat(64),
            InitialAdmissionOrigin.NO_PRIOR_POINTER,
            1L,
            null),
        UUID.fromString(holdId),
        UUID.randomUUID());
  }
}
