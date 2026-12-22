package net.firedevops.firemud.gamesession.service;

import io.grpc.Deadline;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient.FixtureStartRegion;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;

/** Resolves a canonical region through the authenticated World lifecycle owner read. */
public final class CanonicalRegionBootstrapAssignmentResolver {
  private static final UUID NIL_UUID = new UUID(0L, 0L);

  private final WorldCanonicalInstanceLifecycleClient lifecycleClient;

  public CanonicalRegionBootstrapAssignmentResolver(
      WorldCanonicalInstanceLifecycleClient lifecycleClient) {
    this.lifecycleClient = Objects.requireNonNull(lifecycleClient, "lifecycleClient");
  }

  /**
   * Reads World-owned lifecycle evidence and resolves one exact canonical region assignment.
   *
   * <p>The result is only a validated source assignment. It does not create runtime ownership,
   * initialize a tick timeline, or grant admission.
   */
  public Assignment resolve(
      WorldCanonicalInstanceLifecycleEvidence.Request request, UUID canonicalRegionId) {
    return resolve(request, canonicalRegionId, null);
  }

  public Assignment resolve(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      UUID canonicalRegionId,
      Deadline operationDeadline) {
    Objects.requireNonNull(request, "request");
    requireNonNil(canonicalRegionId, "canonicalRegionId");

    WorldCanonicalInstanceLifecycleEvidence evidence =
        operationDeadline == null
            ? lifecycleClient.read(request)
            : lifecycleClient.read(request, operationDeadline);
    if (evidence == null) {
      throw new IllegalStateException("World lifecycle client returned no owner evidence");
    }
    if (!request.equals(evidence.request())) {
      throw new IllegalStateException(
          "World lifecycle response is not bound to the exact requested target");
    }
    if (!"ACTIVE".equals(evidence.lifecycleStatus())) {
      throw new IllegalStateException("World lifecycle evidence is not ACTIVE");
    }

    Map<UUID, UUID> assignments = evidence.operationalRegionAssignments();
    UUID operationalRegionId = assignments.get(canonicalRegionId);
    if (operationalRegionId == null) {
      throw new IllegalStateException(
          "World lifecycle evidence has no operational assignment for the canonical region");
    }
    requireNonNil(operationalRegionId, "operationalRegionId");
    return new Assignment(evidence, canonicalRegionId, operationalRegionId);
  }

  /** Resolves the actual fixed-preset starter region through a separate owner observation. */
  public Assignment resolveFixture(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      long expectedLifecycleEpoch,
      Deadline operationDeadline) {
    var observed =
        lifecycleClient.readRunOwnedFixtureStartRegion(
            request, expectedLifecycleEpoch, operationDeadline);
    if (observed == null
        || !request.equals(observed.lifecycle().request())
        || !"ACTIVE".equals(observed.lifecycle().lifecycleStatus())
        || observed.lifecycle().lifecycleEpoch() != expectedLifecycleEpoch) {
      throw new IllegalStateException(
          "World fixture starter region differs from its requested lifecycle");
    }
    return new Assignment(observed);
  }

  private static void requireNonNil(UUID value, String fieldName) {
    if (value == null || NIL_UUID.equals(value)) {
      throw new IllegalArgumentException(fieldName + " must be a non-nil UUID");
    }
  }

  /**
   * Immutable region assignment. Real fixture assignments carry the authenticated World starter
   * room and region observation.
   */
  public static final class Assignment {
    private final WorldCanonicalInstanceLifecycleEvidence.Request request;
    private final UUID canonicalRegionId;
    private final UUID operationalRegionId;
    private final String lifecycleStatus;
    private final long lifecycleEpoch;
    private final long lifecycleRowVersion;
    private final UUID captureId;
    private final String graphSha256;
    private final String preparationInputDigest;
    private final FixtureStartRegion fixtureRegion;

    private Assignment(
        WorldCanonicalInstanceLifecycleEvidence evidence,
        UUID canonicalRegionId,
        UUID operationalRegionId) {
      this.request = evidence.request();
      this.canonicalRegionId = canonicalRegionId;
      this.operationalRegionId = operationalRegionId;
      this.lifecycleStatus = evidence.lifecycleStatus();
      this.lifecycleEpoch = evidence.lifecycleEpoch();
      this.lifecycleRowVersion = evidence.rowVersion();
      this.captureId = evidence.captureId();
      this.graphSha256 = evidence.graphSha256();
      this.preparationInputDigest = evidence.preparationInputDigest();
      this.fixtureRegion = null;
    }

    private Assignment(FixtureStartRegion fixtureRegion) {
      this(
          fixtureRegion.lifecycle(),
          fixtureRegion.canonicalRegionId(),
          fixtureRegion.operationalRegionId(),
          fixtureRegion);
    }

    private Assignment(
        WorldRunOwnedFixtureLifecycleEvidence evidence,
        UUID canonicalRegionId,
        UUID operationalRegionId,
        FixtureStartRegion fixtureRegion) {
      this.fixtureRegion = fixtureRegion;
      this.request = evidence.request();
      this.canonicalRegionId = canonicalRegionId;
      this.operationalRegionId = operationalRegionId;
      this.lifecycleStatus = evidence.lifecycleStatus();
      this.lifecycleEpoch = evidence.lifecycleEpoch();
      this.lifecycleRowVersion = evidence.rowVersion();
      this.captureId = null;
      this.graphSha256 = null;
      this.preparationInputDigest = evidence.preparationInputDigest();
    }

    /**
     * Pre-v1 gate waiver (ADR 0185) stand-in for callers that still supply their fixture region
     * identities. The authenticated fixture placement flow uses the independent topology read.
     */
    public static Assignment preV1RunOwnedFixture(
        PreV1GateWaivers waivers,
        WorldRunOwnedFixtureLifecycleEvidence evidence,
        UUID canonicalRegionId,
        UUID operationalRegionId) {
      if (waivers == null || !waivers.enabled()) {
        throw new IllegalStateException("Run-owned fixture region assignment requires waivers");
      }
      Objects.requireNonNull(evidence, "evidence");
      if (!"ACTIVE".equals(evidence.lifecycleStatus())) {
        throw new IllegalStateException("World fixture lifecycle evidence is not ACTIVE");
      }
      requireNonNil(canonicalRegionId, "canonicalRegionId");
      requireNonNil(operationalRegionId, "operationalRegionId");
      return new Assignment(evidence, canonicalRegionId, operationalRegionId, null);
    }

    /** True for fixture lifecycle evidence, which has no capture or graph. */
    public boolean runOwnedFixture() {
      return captureId == null;
    }

    FixtureStartRegion fixtureRegion() {
      return fixtureRegion;
    }

    public WorldCanonicalInstanceLifecycleEvidence.Request request() {
      return request;
    }

    public UUID canonicalRegionId() {
      return canonicalRegionId;
    }

    public UUID operationalRegionId() {
      return operationalRegionId;
    }

    public String lifecycleStatus() {
      return lifecycleStatus;
    }

    public long lifecycleEpoch() {
      return lifecycleEpoch;
    }

    public long lifecycleRowVersion() {
      return lifecycleRowVersion;
    }

    public UUID captureId() {
      return captureId;
    }

    public String graphSha256() {
      return graphSha256;
    }

    public String preparationInputDigest() {
      return preparationInputDigest;
    }
  }
}
