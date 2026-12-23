package net.firedevops.firemud.gamesession.service;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;

/**
 * Joins World’s fresh initial-room region observation to an independent authenticated lifecycle
 * owner read. The result is an initial-placement consequence only; it grants no admission or
 * region-runtime ownership.
 */
public final class CanonicalInitialPlayerLocationRegionResolver {
  private final CanonicalInitialPlayerLocationClient initialLocationClient;
  private final CanonicalRegionBootstrapAssignmentResolver lifecycleResolver;

  public CanonicalInitialPlayerLocationRegionResolver(
      CanonicalInitialPlayerLocationClient initialLocationClient,
      CanonicalRegionBootstrapAssignmentResolver lifecycleResolver) {
    this.initialLocationClient =
        Objects.requireNonNull(initialLocationClient, "initialLocationClient");
    this.lifecycleResolver = Objects.requireNonNull(lifecycleResolver, "lifecycleResolver");
  }

  /**
   * Reads the exact current initial-room consequence, then revalidates it through World lifecycle.
   */
  public ResolvedRegion resolve(CanonicalInitialPlayerLocationRequest request) {
    return resolve(request, null);
  }

  /** Shares the receiving operation's deadline across placement and lifecycle reads. */
  public ResolvedRegion resolve(
      CanonicalInitialPlayerLocationRequest request, Deadline operationDeadline) {
    Objects.requireNonNull(request, "request");
    CanonicalInitialPlayerLocationRegionResponse observed =
        operationDeadline == null
            ? initialLocationClient.readInitialPlayerLocationRegion(request)
            : initialLocationClient.readInitialPlayerLocationRegion(request, operationDeadline);
    if (request.getSchemaVersion() == 3) {
      return resolveFixture(request, observed, operationDeadline);
    }
    var lifecycle = observed.getLifecycle();
    WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest =
        WorldCanonicalInstanceLifecycleEvidence.Request.fromStored(
            lifecycle.getCanonicalRequestBytes().toByteArray());
    UUID canonicalRegionId = UUID.fromString(observed.getCanonicalRegionInstanceUuid());
    CanonicalRegionBootstrapAssignmentResolver.Assignment current =
        operationDeadline == null
            ? lifecycleResolver.resolve(lifecycleRequest, canonicalRegionId)
            : lifecycleResolver.resolve(lifecycleRequest, canonicalRegionId, operationDeadline);
    if (!request.getExpectedTarget().equals(observed.getExpectedTarget())
        || !lifecycleRequest.equals(current.request())
        || !lifecycle.getLifecycleStatus().equals(current.lifecycleStatus())
        || lifecycle.getLifecycleEpoch() != current.lifecycleEpoch()
        || lifecycle.getRowVersion() != current.lifecycleRowVersion()
        || !lifecycle.getCaptureUuid().equals(current.captureId().toString())
        || !lifecycle.getGraphSha256().equals(current.graphSha256())
        || !lifecycle.getPreparationInputDigest().equals(current.preparationInputDigest())
        || !canonicalRegionId.equals(current.canonicalRegionId())
        || !observed.getOperationalRegionUuid().equals(current.operationalRegionId().toString())) {
      throw new IllegalStateException(
          "World initial-location region consequence changed during lifecycle revalidation");
    }
    return new ResolvedRegion(observed, current);
  }

  /** Reads live region assignment independently of the actor's original or current room. */
  public CanonicalRegionBootstrapAssignmentResolver.Assignment resolveCurrentRegion(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      UUID canonicalRegionId,
      Deadline operationDeadline) {
    return lifecycleResolver.resolve(
        request, canonicalRegionId, Objects.requireNonNull(operationDeadline, "operationDeadline"));
  }

  private ResolvedRegion resolveFixture(
      CanonicalInitialPlayerLocationRequest request,
      CanonicalInitialPlayerLocationRegionResponse observed,
      Deadline operationDeadline) {
    var evidence =
        WorldRunOwnedFixtureLifecycleEvidence.fromStored(
            observed.getFixtureLifecycleEvidence().toByteArray());
    var assignment =
        lifecycleResolver.resolveFixture(
            evidence.request(), request.getActiveLifecycleEpoch(), operationDeadline);
    var current = assignment.fixtureRegion();
    if (current == null
        || !request.getExpectedTarget().equals(observed.getExpectedTarget())
        || !evidence.equals(current.lifecycle())
        || observed.getPrivateWorldInstanceKey() != current.worldInstanceId()
        || observed.getObservedRuntimeRoomKey() != current.runtimeRoomInstanceId()
        || !observed
            .getPlacementResult()
            .getStartLocation()
            .getRoomTemplateUuid()
            .equals(current.roomTemplateId().toString())
        || !observed.getCanonicalRegionInstanceUuid().equals(current.canonicalRegionId().toString())
        || !observed.getOperationalRegionUuid().equals(current.operationalRegionId().toString())) {
      throw new IllegalStateException(
          "World fixture initial-location region changed during independent topology revalidation");
    }
    return new ResolvedRegion(observed, assignment);
  }

  /** Immutable resolved observation; consumers must still revalidate at their binding gate. */
  public static final class ResolvedRegion {
    /**
     * Pre-v1 gate waiver (ADR 0185) stand-in for legacy Game Session-built fixture observations.
     * The observation and assignment must name the same exact regions.
     */
    public static ResolvedRegion preV1RunOwnedFixture(
        CanonicalInitialPlayerLocationRegionResponse observation,
        CanonicalRegionBootstrapAssignmentResolver.Assignment fixtureAssignment) {
      Objects.requireNonNull(observation, "observation");
      Objects.requireNonNull(fixtureAssignment, "fixtureAssignment");
      if (!fixtureAssignment.runOwnedFixture()
          || !observation
              .getCanonicalRegionInstanceUuid()
              .equals(fixtureAssignment.canonicalRegionId().toString())
          || !observation
              .getOperationalRegionUuid()
              .equals(fixtureAssignment.operationalRegionId().toString())) {
        throw new IllegalArgumentException(
            "Run-owned fixture observation must name its exact fixture assignment");
      }
      return new ResolvedRegion(observation, fixtureAssignment);
    }

    private final CanonicalInitialPlayerLocationRegionResponse observation;
    private final CanonicalRegionBootstrapAssignmentResolver.Assignment lifecycleAssignment;

    private ResolvedRegion(
        CanonicalInitialPlayerLocationRegionResponse observation,
        CanonicalRegionBootstrapAssignmentResolver.Assignment lifecycleAssignment) {
      this.observation = Objects.requireNonNull(observation, "observation");
      this.lifecycleAssignment = Objects.requireNonNull(lifecycleAssignment, "lifecycleAssignment");
    }

    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP",
        justification =
            "Generated protobuf messages are immutable; the validated observation cannot be changed by its consumer.")
    public CanonicalInitialPlayerLocationRegionResponse observation() {
      return observation;
    }

    public CanonicalRegionBootstrapAssignmentResolver.Assignment lifecycleAssignment() {
      return lifecycleAssignment;
    }

    public boolean runOwnedFixture() {
      return lifecycleAssignment.runOwnedFixture();
    }

    public UUID canonicalRegionInstanceId() {
      return lifecycleAssignment.canonicalRegionId();
    }

    public UUID operationalRegionId() {
      return lifecycleAssignment.operationalRegionId();
    }
  }
}
