package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.Request;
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

  @Test
  void countsOverduePendingObservationAndRevisitsTheSameHoldAfterWrap() {
    var request =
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
            "first-open",
            "a".repeat(64),
            InitialAdmissionOrigin.NO_PRIOR_POINTER,
            1L,
            null);
    UUID holdId = UUID.randomUUID();
    var hold = new HoldIdentity(request, holdId, UUID.randomUUID());
    var proof =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            hold,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.PENDING,
            null,
            null,
            null,
            false,
            null);
    var nextHold = new HoldIdentity(request, UUID.randomUUID(), UUID.randomUUID());
    var nextProof =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            nextHold,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.PENDING,
            null,
            null,
            null,
            false,
            null);
    var visits = new ArrayList<HoldIdentity>();
    var meters = new SimpleMeterRegistry();
    try {
      var reconciler =
          new RunOwnedFixturePendingHoldReconciler(
              after ->
                  after == null
                      ? new FixturePendingPage(List.of(hold), holdId, Set.of(holdId))
                      : new FixturePendingPage(List.of(nextHold), null),
              identity -> {
                visits.add(identity);
                return identity.equals(hold) ? proof : nextProof;
              },
              meters);
      var counter =
          meters.counter(
              "world_initial_admission_bind_overdue_observations_total",
              "error_code",
              "GS_OWNER_PENDING");
      reconciler.reconcile();
      assertThat(counter.count()).isEqualTo(1.0);
      assertThat(visits).containsExactly(hold);
      reconciler.reconcile();
      assertThat(counter.count()).isEqualTo(1.0);
      reconciler.reconcile();
      assertThat(counter.count()).isEqualTo(2.0);
      assertThat(visits).containsExactly(hold, nextHold, hold);
    } finally {
      meters.close();
    }
  }
}
