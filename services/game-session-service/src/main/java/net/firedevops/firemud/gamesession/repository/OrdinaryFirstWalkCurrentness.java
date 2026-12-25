package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Result;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation.CurrentGameInstanceStatus;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionLaunchTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest.OriginKind;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Asks World, before a new {@code playable-dev} effect, whether the open realm's instance is still
 * covered by a current first-walk registration. The answer holds only for the moment of the read;
 * World checks again inside its own writes.
 */
public final class OrdinaryFirstWalkCurrentness {
  private final CanonicalGameInstanceLaunchAssociationRepository launches;
  private final GrpcFirstWalkInstanceSourceClient world;

  public OrdinaryFirstWalkCurrentness(
      CanonicalGameInstanceLaunchAssociationRepository launches,
      GrpcFirstWalkInstanceSourceClient world) {
    this.launches = Objects.requireNonNull(launches, "launches");
    this.world = Objects.requireNonNull(world, "world");
  }

  public Result requireServing(CanonicalPlayableTarget target) {
    return requireServing(target, Deadline.after(5, TimeUnit.SECONDS));
  }

  /** Refuses unless this exact OPEN target is running here and ACTIVE and registered in World. */
  public Result requireServing(CanonicalPlayableTarget target, Deadline deadline) {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(deadline, "deadline");
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("First-walk currentness must be read outside a transaction");
    }
    if (!FirstWalkInstanceSourceCodec.NAMESPACE.equals(target.targetNamespace())
        || !"SHARED".equals(target.playableStateScope())
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || target.initialAdmissionOriginKind() != OriginKind.NO_PRIOR_POINTER
        || target.pointerVersion() != 1
        || target.expectedPriorPointerVersion() != null) throw notServing();
    var before = read(target);
    var association = before.association();
    if (association.isRunOwnedFixture()
        || association.currentGameInstanceStatus() != CurrentGameInstanceStatus.RUNNING
        || !target.worldSlug().equals(association.worldSlug())
        || !target.playableStateNamespaceId().equals(association.playableStateNamespaceId())
        || !target.canonicalVersionId().equals(association.canonicalVersionId())
        || target.gameSessionTenantId() != association.gameSessionTenantId()
        || target.gameInstanceId() != before.gameInstanceId()
        || target.runtimeVersionId() != before.runtimeVersionId()) throw notServing();
    var observed = world.read(request(association), deadline);
    if (!"ACTIVE".equals(observed.lifecycle().lifecycleStatus())
        || observed.lifecycle().lifecycleEpoch() != target.activeWorldEpoch()) throw notServing();
    if (!before.equals(read(target))) {
      throw new IllegalStateException("First-walk serving target changed during its read");
    }
    return observed;
  }

  /**
   * The current World registration of one just-launched instance, before any player target exists.
   * Refuses unless it is RUNNING here and ACTIVE and registered in World.
   */
  public Result requireLaunched(UUID canonicalTenantId, UUID realmId, UUID gameInstanceId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("First-walk currentness must be read outside a transaction");
    }
    var association = read(canonicalTenantId, realmId, gameInstanceId).association();
    if (association.isRunOwnedFixture()
        || association.currentGameInstanceStatus() != CurrentGameInstanceStatus.RUNNING) {
      throw notServing();
    }
    return world.read(request(association), Deadline.after(5, TimeUnit.SECONDS)).requireActive();
  }

  private CanonicalInitialAdmissionLaunchTarget read(CanonicalPlayableTarget target) {
    return read(target.canonicalTenantId(), target.realmId(), target.canonicalGameInstanceId());
  }

  private CanonicalInitialAdmissionLaunchTarget read(
      UUID canonicalTenantId, UUID realmId, UUID gameInstanceId) {
    return launches
        .readForInitialAdmission(
            FirstWalkInstanceSourceCodec.NAMESPACE, canonicalTenantId, realmId, gameInstanceId)
        .orElseThrow(OrdinaryFirstWalkCurrentness::notServing);
  }

  private static WorldCanonicalInstanceLifecycleEvidence.Request request(
      CanonicalGameInstanceLaunchAssociation association) {
    var binding = association.launchBindingEvidence();
    return new WorldCanonicalInstanceLifecycleEvidence.Request(
        WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
        UUID.randomUUID(),
        association.targetNamespace(),
        association.canonicalTenantId(),
        association.worldSlug(),
        association.gameInstanceUuid(),
        association.playableStateNamespaceId(),
        association.playableStateScope().name(),
        association.publicProduction(),
        association.controlPlaneRequestId(),
        association.canonicalVersionId(),
        binding.descriptor().requestDigest(),
        binding.descriptor().resultDigest(),
        binding.releaseAttestation().evidenceDigest());
  }

  private static NotServingException notServing() {
    return new NotServingException();
  }

  /** A definite answer that the target is not served, unlike a check that could not finish. */
  static final class NotServingException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    NotServingException() {
      super("Current first-walk serving target is unavailable");
    }
  }
}
