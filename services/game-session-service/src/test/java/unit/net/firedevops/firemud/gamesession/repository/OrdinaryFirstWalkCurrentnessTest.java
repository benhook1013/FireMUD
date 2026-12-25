package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Result;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation.CurrentGameInstanceStatus;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionLaunchTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest.OriginKind;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class OrdinaryFirstWalkCurrentnessTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String NAMESPACE = "playable-dev";
  private final CanonicalGameInstanceLaunchAssociationRepository launches =
      mock(CanonicalGameInstanceLaunchAssociationRepository.class);
  private final GrpcFirstWalkInstanceSourceClient world =
      mock(GrpcFirstWalkInstanceSourceClient.class);
  private final CanonicalGameInstanceLaunchAssociation association =
      mock(CanonicalGameInstanceLaunchAssociation.class, RETURNS_DEEP_STUBS);
  private final CanonicalInitialAdmissionLaunchTarget launch =
      mock(CanonicalInitialAdmissionLaunchTarget.class);
  private final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
  private final WorldCanonicalInstanceLifecycleEvidence lifecycle =
      mock(WorldCanonicalInstanceLifecycleEvidence.class, RETURNS_DEEP_STUBS);
  private final OrdinaryFirstWalkCurrentness currentness =
      new OrdinaryFirstWalkCurrentness(launches, world);

  OrdinaryFirstWalkCurrentnessTest() {
    UUID tenant = UUID.randomUUID();
    UUID realm = UUID.randomUUID();
    UUID instance = UUID.randomUUID();
    UUID state = UUID.randomUUID();
    UUID version = UUID.randomUUID();
    when(target.targetNamespace()).thenReturn(NAMESPACE);
    when(target.playableStateScope()).thenReturn("SHARED");
    when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
    when(target.initialAdmissionOriginKind()).thenReturn(OriginKind.NO_PRIOR_POINTER);
    when(target.pointerVersion()).thenReturn(1L);
    when(target.expectedPriorPointerVersion()).thenReturn(null);
    when(target.canonicalTenantId()).thenReturn(tenant);
    when(target.realmId()).thenReturn(realm);
    when(target.canonicalGameInstanceId()).thenReturn(instance);
    when(target.playableStateNamespaceId()).thenReturn(state);
    when(target.canonicalVersionId()).thenReturn(version);
    when(target.worldSlug()).thenReturn("world");
    when(target.gameSessionTenantId()).thenReturn(1L);
    when(target.gameInstanceId()).thenReturn(2L);
    when(target.runtimeVersionId()).thenReturn(3L);
    when(target.activeWorldEpoch()).thenReturn(4L);
    when(association.targetNamespace()).thenReturn(NAMESPACE);
    when(association.canonicalTenantId()).thenReturn(tenant);
    when(association.gameInstanceUuid()).thenReturn(instance);
    when(association.playableStateNamespaceId()).thenReturn(state);
    when(association.playableStateScope()).thenReturn(RealmEntryPolicy.StateScope.SHARED);
    when(association.publicProduction()).thenReturn(true);
    when(association.canonicalVersionId()).thenReturn(version);
    when(association.worldSlug()).thenReturn("world");
    when(association.controlPlaneRequestId()).thenReturn("first-walk-launch");
    when(association.gameSessionTenantId()).thenReturn(1L);
    when(association.currentGameInstanceStatus()).thenReturn(CurrentGameInstanceStatus.RUNNING);
    var binding = association.launchBindingEvidence();
    when(binding.descriptor().requestDigest()).thenReturn(DIGEST);
    when(binding.descriptor().resultDigest()).thenReturn(DIGEST);
    when(binding.releaseAttestation().evidenceDigest()).thenReturn(DIGEST);
    when(launch.association()).thenReturn(association);
    when(launch.gameInstanceId()).thenReturn(2L);
    when(launch.runtimeVersionId()).thenReturn(3L);
    when(launches.readForInitialAdmission(NAMESPACE, tenant, realm, instance))
        .thenReturn(Optional.of(launch));
    when(lifecycle.request().targetNamespace()).thenReturn(NAMESPACE);
    when(lifecycle.lifecycleStatus()).thenReturn("ACTIVE");
    when(lifecycle.lifecycleEpoch()).thenReturn(4L);
    var current =
        new Result(
            lifecycle,
            new Identity(7, DIGEST, UUID.randomUUID(), UUID.randomUUID(), "controlled-generation"));
    when(world.read(any(), any())).thenReturn(current);
  }

  @Test
  void acceptsTheExactRunningTargetWithItsCurrentRegistration() {
    assertThat(currentness.requireServing(target).identity().revision()).isEqualTo(7);
  }

  @Test
  void refusesAnotherNamespaceOrRealmHistoryBeforeAnyRead() {
    refusesBeforeRead(() -> when(target.targetNamespace()).thenReturn("dev"));
    when(target.targetNamespace()).thenReturn(NAMESPACE);
    refusesBeforeRead(() -> when(target.pointerVersion()).thenReturn(2L));
    when(target.pointerVersion()).thenReturn(1L);
    TransactionSynchronizationManager.initSynchronization();
    try {
      refusesBeforeRead(() -> {});
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void refusesFixtureStoppedChangedOrUnregisteredInstances() {
    refuses(changed -> when(association.isRunOwnedFixture()).thenReturn(changed));
    refuses(changed ->
        when(association.currentGameInstanceStatus())
            .thenReturn(
                changed ? CurrentGameInstanceStatus.STOPPING : CurrentGameInstanceStatus.RUNNING));
    refuses(changed -> when(lifecycle.lifecycleEpoch()).thenReturn(changed ? 5L : 4L));
    refuses(changed ->
        when(lifecycle.lifecycleStatus()).thenReturn(changed ? "TERMINATING" : "ACTIVE"));
    when(world.read(any(), any()))
        .thenThrow(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
    assertThatThrownBy(() -> currentness.requireServing(target))
        .isInstanceOf(io.grpc.StatusRuntimeException.class);
  }

  @Test
  void refusesWhenTheLaunchRowChangesDuringTheWorldRead() {
    when(launches.readForInitialAdmission(any(), any(), any(), any()))
        .thenReturn(Optional.of(launch), Optional.empty());
    assertThatThrownBy(() -> currentness.requireServing(target))
        .isInstanceOf(IllegalStateException.class);
  }

  private void refusesBeforeRead(Runnable change) {
    change.run();
    assertThatThrownBy(() -> currentness.requireServing(target))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(world);
  }

  private void refuses(Consumer<Boolean> change) {
    change.accept(true);
    assertThatThrownBy(() -> currentness.requireServing(target))
        .isInstanceOf(OrdinaryFirstWalkCurrentness.NotServingException.class);
    change.accept(false);
    assertThat(currentness.requireServing(target)).isNotNull();
  }
}
