package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionRuntimeStatusRepository.Source;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Snapshot;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import org.junit.jupiter.api.Test;

class CanonicalGameplayRegionExecutionCurrentnessTest {
  private static Source source(String namespace, long lifecycleEpoch, String graph) {
    UUID tenant = UUID.fromString("33333333-3333-4333-8333-333333333333");
    UUID world = UUID.fromString("44444444-4444-4444-8444-444444444444");
    var request =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.fromString("99999999-9999-4999-8999-999999999999"),
            namespace,
            tenant,
            "test-world",
            world,
            UUID.fromString("77777777-7777-4777-8777-777777777777"),
            "SHARED",
            true,
            "ordinary-execution-currentness",
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            "sha256:" + "3".repeat(64));
    return new Source(
        tenant,
        world,
        UUID.fromString("11111111-1111-4111-8111-111111111111"),
        UUID.fromString("22222222-2222-4222-8222-222222222222"),
        lifecycleEpoch,
        12L,
        request,
        UUID.fromString("88888888-8888-4888-8888-888888888888"),
        graph,
        "sha256:" + "5".repeat(64));
  }

  private static CanonicalRegionBootstrapAssignmentResolver.Assignment assignment(Source source) {
    var result = mock(CanonicalRegionBootstrapAssignmentResolver.Assignment.class);
    when(result.request()).thenReturn(source.lifecycleRequest());
    when(result.lifecycleStatus()).thenReturn("ACTIVE");
    when(result.canonicalRegionId()).thenReturn(source.canonicalRegionId());
    when(result.operationalRegionId()).thenReturn(source.regionId());
    when(result.lifecycleEpoch()).thenReturn(source.lifecycleEpoch());
    when(result.lifecycleRowVersion()).thenReturn(source.lifecycleRowVersion());
    when(result.captureId()).thenReturn(source.captureId());
    when(result.graphSha256()).thenReturn(source.graphSha256());
    when(result.preparationInputDigest()).thenReturn(source.preparationInputDigest());
    return result;
  }

  @Test
  void missingCanonicalPendingLedgerRefusesNewDispatchEvenWithCurrentWorldAssignment() {
    var source = source("test", 7L, "4".repeat(64));
    CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(source, assignment(source));
    var owner =
        new Owner(
            source.tenantId(),
            source.gameInstanceId(),
            source.regionId(),
            1,
            7,
            "a".repeat(64),
            "game-session-service",
            "owner");
    var empty = new Snapshot(owner, -1, null, null, null);
    assertThatThrownBy(() ->
            new CanonicalGameplayRegionExecutionCurrentness.Ledger(
                owner,
                null,
                PendingObservation.ABSENT,
                mock(OperationDeadline.class),
                Clock.systemUTC()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() ->
            new CanonicalGameplayRegionExecutionCurrentness.Ledger(
                owner,
                empty,
                PendingObservation.STAGED,
                mock(OperationDeadline.class),
                Clock.systemUTC()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact canonical movement ledger unavailable");
  }

  @Test
  void rejectsMissingForeignNamespaceChangedGraphOrRegionEpoch() {
    var source = source("test", 7L, "4".repeat(64));
    CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(source, assignment(source));
    assertThatThrownBy(
            () -> CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(source, null))
        .isInstanceOf(IllegalStateException.class);
    for (var changed :
        List.of(
            source("foreign", 7L, "4".repeat(64)),
            source("test", 7L, "6".repeat(64)),
            source("test", 8L, "4".repeat(64)))) {
      assertThatThrownBy(() ->
              CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(
                  source, assignment(changed)))
          .isInstanceOf(IllegalStateException.class);
    }
    var changed = assignment(source);
    when(changed.operationalRegionId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() ->
            CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(source, changed))
        .isInstanceOf(IllegalStateException.class);
    var inactive = assignment(source);
    when(inactive.lifecycleStatus()).thenReturn("TERMINATING");
    assertThatThrownBy(() ->
            CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(source, inactive))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void fixtureAndPlacementOnlySourcesCannotSupplyOrdinaryCurrentness() {
    var authored = source("test", 7L, "4".repeat(64));
    var fixture =
        new Source(
            authored.tenantId(),
            authored.gameInstanceId(),
            authored.canonicalRegionId(),
            authored.regionId(),
            authored.lifecycleEpoch(),
            authored.lifecycleRowVersion(),
            authored.lifecycleRequest(),
            null,
            null,
            authored.preparationInputDigest(),
            CanonicalGameplayRegionRuntimeStatusRepository.RUN_OWNED_FIXTURE_SOURCE_KIND);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(
                fixture, assignment(authored)))
        .isInstanceOf(IllegalStateException.class);
    CanonicalGameplayRegionLeaseOwner.PlacementSource placementOnly =
        (request, deadline) -> {
          throw new AssertionError("current-region read must not reread initial placement");
        };
    assertThatThrownBy(
            () -> placementOnly.readCurrentRegion(authored, Deadline.after(5, TimeUnit.SECONDS)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void ordinaryCurrentRegionFacadeUsesLifecycleOwnerWithoutInitialPlacementRead() {
    var source = source("test", 7L, "4".repeat(64));
    var placement =
        mock(net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient.class);
    var lifecycle = mock(CanonicalRegionBootstrapAssignmentResolver.class);
    var deadline = Deadline.after(5, TimeUnit.SECONDS);
    var assignment = assignment(source);
    when(lifecycle.resolve(source.lifecycleRequest(), source.canonicalRegionId(), deadline))
        .thenReturn(assignment);
    var resolver = new CanonicalInitialPlayerLocationRegionResolver(placement, lifecycle);
    var read = CanonicalGameplayRegionLeaseOwner.PlacementSource.world(resolver);
    CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(
        source, read.readCurrentRegion(source, deadline));
    verifyNoInteractions(placement);
  }
}
