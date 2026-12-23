package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorRuntimeReferenceRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRegionBridgeObligation;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRuntimeActorReference;
import net.firedevops.firemud.gamesession.client.CanonicalPlayerCreatedRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;

/** Manual owner for the initial-NEW region binding mutation and its durable local ACK. */
final class CanonicalGameplayRegionBindingBridgeOwner {
  enum SqlPhase {
    PREPARE,
    ACKNOWLEDGE
  }

  /**
   * Package-private SQL seam for owner-composition lock-order proof; production uses direct calls.
   */
  @FunctionalInterface
  interface SqlPhaseRunner {
    <T> T run(SqlPhase phase, Supplier<T> action);
  }

  private static final SqlPhaseRunner DIRECT_SQL_PHASE_RUNNER =
      new SqlPhaseRunner() {
        @Override
        public <T> T run(SqlPhase phase, Supplier<T> action) {
          return action.get();
        }
      };

  /**
   * Package-private actor port. Production reads Entity's exact original actor reference; the
   * pre-v1 run-owned fixture stand-in (ADR 0185 waiver) supplies its deterministic actor instead.
   * Every read is repeated and compared around each bridge phase.
   */
  @FunctionalInterface
  interface ActorSource {
    CanonicalGameplayRuntimeActorReference read(
        net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request);

    default CanonicalGameplayRuntimeActorReference read(
        net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request,
        Deadline operationDeadline) {
      if (operationDeadline != null && operationDeadline.isExpired()) throw unavailable();
      var reference = read(request);
      if (operationDeadline != null && operationDeadline.isExpired()) throw unavailable();
      return reference;
    }
  }

  private final CanonicalGameplayRegionLeaseOwner regionLeaseOwner;
  private final ActorSource actorSource;

  CanonicalGameplayRegionBindingBridgeOwner(
      CanonicalGameplayRegionLeaseOwner regionLeaseOwner,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient) {
    this(regionLeaseOwner, entityReferenceClient, null);
  }

  CanonicalGameplayRegionBindingBridgeOwner(
      CanonicalGameplayRegionLeaseOwner regionLeaseOwner,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      CanonicalPlayerCreatedRuntimeReferenceClient createdReferenceClient) {
    this(regionLeaseOwner, entityActorSource(entityReferenceClient, createdReferenceClient));
  }

  CanonicalGameplayRegionBindingBridgeOwner(
      CanonicalGameplayRegionLeaseOwner regionLeaseOwner, ActorSource actorSource) {
    this.regionLeaseOwner = Objects.requireNonNull(regionLeaseOwner, "regionLeaseOwner");
    this.actorSource = Objects.requireNonNull(actorSource, "actorSource");
  }

  private static ActorSource entityActorSource(
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      CanonicalPlayerCreatedRuntimeReferenceClient createdReferenceClient) {
    Objects.requireNonNull(entityReferenceClient, "entityReferenceClient");
    return new ActorSource() {
      @Override
      public CanonicalGameplayRuntimeActorReference read(
          net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
        return read(request, null);
      }

      @Override
      public CanonicalGameplayRuntimeActorReference read(
          net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request,
          Deadline operationDeadline) {
        return readEntityReference(
            entityReferenceClient, createdReferenceClient, request, operationDeadline);
      }
    };
  }

  /** Acquires the real region grant/fence, then performs the selected first-NEW bridge. */
  CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement installAndBridge(
      UUID transitionId,
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
    return bridge(regionLeaseOwner.installForTransition(transitionId, request));
  }

  /**
   * Returns the closed same-grant capability so a lost bridge reply can retry without reacquire.
   */
  CanonicalGameplayRegionLeaseOwner.Installation installForTransition(
      UUID transitionId,
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
    return regionLeaseOwner.installForTransition(transitionId, request);
  }

  /**
   * Installs another per-binding bridge under a still-current region installation created by this
   * same manually composed owner. The supplied handle carries private grant authority; no token is
   * accepted or reconstructed by the caller.
   */
  CanonicalGameplayRegionLeaseOwner.Installation installForTransition(
      CanonicalGameplayRegionLeaseOwner.Installation existingRegionInstallation,
      UUID transitionId,
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
    return regionLeaseOwner.installForTransition(existingRegionInstallation, transitionId, request);
  }

  /** Executes only an exact first-NEW bridge from a privately created region installation. */
  CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement bridge(
      CanonicalGameplayRegionLeaseOwner.Installation installation) {
    return bridge(installation, DIRECT_SQL_PHASE_RUNNER);
  }

  CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement bridge(
      CanonicalGameplayRegionLeaseOwner.Installation installation, SqlPhaseRunner sqlPhaseRunner) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(sqlPhaseRunner, "sqlPhaseRunner");
    CanonicalGameplayRegionLeaseOwner.BridgeContext initial =
        regionLeaseOwner.currentBridgeContext(installation);
    if (initial.evidence().expectedPrior() != null
        || initial.evidence().transition().status()
            != net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot
                .Status.PROVISIONAL) {
      throw unavailable();
    }

    CanonicalGameplayRuntimeActorReference reference = readReference(installation.worldRequest);
    CanonicalGameplayRegionLeaseOwner.RegionBridgePreimage initialPreimage =
        regionLeaseOwner.probeRegionSessionBinding(installation, reference);
    sqlPhaseRunner.run(
        SqlPhase.PREPARE,
        () -> regionLeaseOwner.prepareBridge(installation, initialPreimage, reference));

    // The stable operation and current SQL fence are durable before this first physical write.
    CanonicalGameplayRuntimeActorReference beforeWriteReference =
        readReference(installation.worldRequest);
    if (!sameReference(reference, beforeWriteReference)) throw unavailable();
    CanonicalGameplayRegionLeaseOwner.RegionBridgePreimage beforeWritePreimage =
        regionLeaseOwner.probeRegionSessionBinding(installation, beforeWriteReference);
    CanonicalGameplayBindingRegionBridgeObligation prepared =
        sqlPhaseRunner.run(
            SqlPhase.PREPARE,
            () ->
                regionLeaseOwner.prepareBridge(
                    installation, beforeWritePreimage, beforeWriteReference));
    regionLeaseOwner.applyRegionSessionBinding(
        installation, beforeWriteReference, prepared.worldSourceDigest());

    CanonicalGameplayRuntimeActorReference currentReference =
        readReference(installation.worldRequest);
    if (!sameReference(reference, currentReference)) throw unavailable();
    CanonicalGameplayRegionLeaseOwner.RegionBridgePreimage beforeReadbackPreimage =
        regionLeaseOwner.probeRegionSessionBinding(installation, currentReference);
    prepared =
        sqlPhaseRunner.run(
            SqlPhase.PREPARE,
            () ->
                regionLeaseOwner.prepareBridge(
                    installation, beforeReadbackPreimage, currentReference));

    CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback =
        regionLeaseOwner.readBackRegionSessionBinding(
            installation, beforeReadbackPreimage.context().status(), currentReference);
    CanonicalGameplayRuntimeActorReference afterReadbackReference =
        readReference(installation.worldRequest);
    if (!sameReference(reference, afterReadbackReference)) throw unavailable();
    CanonicalGameplayRegionLeaseOwner.RegionBridgePreimage beforeAckPreimage =
        regionLeaseOwner.probeRegionSessionBinding(installation, afterReadbackReference);
    var beforeReadback = beforeReadbackPreimage.context();
    var beforeAck = beforeAckPreimage.context();
    if (!beforeReadback.source().equals(beforeAck.source())
        || !beforeReadback.status().executorFence().equals(beforeAck.status().executorFence())
        || !beforeReadback
            .status()
            .leaseTokenCorrelation()
            .equals(beforeAck.status().leaseTokenCorrelation())) {
      throw unavailable();
    }
    CanonicalGameplayRegionLeaseOwner.requireCurrentSuccessorOwnerStatus(
        beforeReadback.source(), beforeReadback.status(), beforeAck.status());
    prepared =
        sqlPhaseRunner.run(
            SqlPhase.PREPARE,
            () ->
                regionLeaseOwner.prepareBridgeAfterReadback(
                    installation, beforeAckPreimage, afterReadbackReference));

    CanonicalGameplayBindingRegionBridgeObligation acknowledgementPreparation = prepared;
    return sqlPhaseRunner.run(
        SqlPhase.ACKNOWLEDGE,
        () ->
            regionLeaseOwner.acknowledgeBridge(
                installation,
                acknowledgementPreparation,
                beforeAckPreimage.context(),
                afterReadbackReference,
                readback));
  }

  /**
   * Revalidates an original NEW binding through this private region owner and a fresh Entity read.
   */
  CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness
      revalidateOriginalNewFinalBinding(
          CanonicalGameplayRegionLeaseOwner.Installation installation,
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
              finalAdmissionSource) {
    Clock clock = Clock.systemUTC();
    return revalidateOriginalNewFinalBinding(
        installation, finalAdmissionSource, OperationDeadline.start(clock, Long.MAX_VALUE), clock);
  }

  CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness
      revalidateOriginalNewFinalBinding(
          CanonicalGameplayRegionLeaseOwner.Installation installation,
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
              finalAdmissionSource,
          OperationDeadline operation,
          Clock clock) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(finalAdmissionSource, "finalAdmissionSource");
    CanonicalGameplayRuntimeActorReference before =
        readReference(installation.worldRequest, operation.toGrpcDeadline(clock));
    var currentness =
        regionLeaseOwner.revalidateOriginalNewFinalBinding(
            installation, finalAdmissionSource, before, operation);
    var freshness = currentness.grantDeadline();
    OperationDeadline readback = freshness == null ? operation : operation.withLimit(freshness);
    CanonicalGameplayRuntimeActorReference after =
        readReference(installation.worldRequest, readback.toGrpcDeadline(clock));
    if (!sameReference(before, after)
        || !currentness.proof().matchesCurrentEntityReference(after)) {
      throw unavailable();
    }
    regionLeaseOwner.requireCurrentFinalBindingOwner(installation, currentness, readback);
    return currentness;
  }

  OperationDeadline requireCurrentTransferredOriginal(
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource original,
      OperationDeadline operation) {
    return regionLeaseOwner.requireCurrentTransferredOriginal(installation, original, operation);
  }

  private CanonicalGameplayRuntimeActorReference readReference(
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
    return readReference(request, null);
  }

  private CanonicalGameplayRuntimeActorReference readReference(
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request,
      Deadline operationDeadline) {
    var reference = actorSource.read(request, operationDeadline);
    if (reference == null) throw unavailable();
    return reference;
  }

  private static CanonicalGameplayRuntimeActorReference readEntityReference(
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      CanonicalPlayerCreatedRuntimeReferenceClient createdReferenceClient,
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request,
      Deadline operationDeadline) {

    var origin = CanonicalGameplayActorOrigins.fromWorldRequest(request);
    if (origin instanceof CanonicalGameplayRuntimeActorReference.CreationOrigin) {
      if (createdReferenceClient == null) throw unavailable();
      var target = request.getExpectedTarget();
      var entityRequest =
          PlayerCreatedActorRuntimeReferenceRequest.newBuilder()
              .setSchemaVersion(1)
              .setOrigin(request.getPlayerCreatedOrigin())
              .setTenantUuid(target.getCanonicalTenantUuid())
              .setAccountUuid(request.getCanonicalAccountUuid())
              .setPlayableStateNamespaceUuid(target.getPlayableStateNamespaceUuid())
              .setGameInstanceUuid(target.getGameInstanceId())
              .setCharacterUuid(request.getCharacterUuid())
              .setCanonicalVersionUuid(target.getCanonicalVersionUuid())
              .setRealmUuid(target.getRealmUuid())
              .setWorldSlug(target.getWorldSlug())
              .setRealmSlug(target.getRealmSlug())
              .build();
      return operationDeadline == null
          ? createdReferenceClient.read(entityRequest)
          : createdReferenceClient.read(entityRequest, operationDeadline);
    }
    var entityRequest = entityRequest(request);
    return operationDeadline == null
        ? entityReferenceClient.read(entityRequest)
        : entityReferenceClient.read(entityRequest, operationDeadline);
  }

  private static ReadPreseededActorRuntimeReferenceRequest entityRequest(
      net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest request) {
    return ReadPreseededActorRuntimeReferenceRequest.newBuilder()
        .setSchemaVersion(
            CanonicalPreseededActorRuntimeReferenceClient.schemaVersion(
                request.getExpectedTarget()))
        .setAssignmentUuid(request.getAssignmentUuid())
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setExpectedTarget(request.getExpectedTarget())
        .setCharacterUuid(request.getCharacterUuid())
        .setIntentDigest(request.getAssignmentIntentDigest())
        .build();
  }

  private static boolean sameReference(
      CanonicalGameplayRuntimeActorReference expected,
      CanonicalGameplayRuntimeActorReference actual) {
    return CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest(expected)
        .equals(CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest(actual));
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException(
        "Canonical first-NEW region bridge requires the exact current fenced source and readback");
  }
}
