package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import io.grpc.Deadline;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Result;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterEntryPolicy;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterClient.VerifiedPreseededAssignment;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient.RuntimeActorReference;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;

/** Places the joined player's assigned character in World and prepares its provisional binding. */
final class OrdinaryDevAdmissionPreparationOwner
    implements OrdinaryGameplayAdmissionOwner.PreparationOwner {
  private final OrdinaryDevPreseededRosterSource roster;
  private final CanonicalPreseededActorRuntimeReferenceClient actors;
  private final CanonicalInitialPlayerLocationClient world;
  private final CanonicalInitialPlayerLocationRegionResolver regions;
  private final OrdinaryFirstWalkCurrentness firstWalk;
  private final OrdinaryDevProvisionalAdmissionOwner provisional;
  private final Clock clock;

  OrdinaryDevAdmissionPreparationOwner(
      OrdinaryDevPreseededRosterSource roster,
      CanonicalPreseededActorRuntimeReferenceClient actors,
      CanonicalInitialPlayerLocationClient world,
      CanonicalInitialPlayerLocationRegionResolver regions,
      OrdinaryFirstWalkCurrentness firstWalk,
      OrdinaryDevProvisionalAdmissionOwner provisional,
      Clock clock) {
    this.roster = Objects.requireNonNull(roster);
    this.actors = Objects.requireNonNull(actors);
    this.world = Objects.requireNonNull(world);
    this.regions = Objects.requireNonNull(regions);
    this.firstWalk = Objects.requireNonNull(firstWalk);
    this.provisional = Objects.requireNonNull(provisional);
    this.clock = Objects.requireNonNull(clock);
  }

  @Override
  public OrdinaryGameplayAdmissionOwner.PreparedOriginal prepare(
      OrdinaryGameplayAdmissionOwner.Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    attempt.requireJoin(join);
    var target = join.scope().publicTarget();
    var account = login.evidence().accountId();
    var deadline =
        deadline(
            login.evidence().expiresAtEpochSecond(),
            join.scope().issued().connectScopeExpiresAtInstant(),
            clock);
    final Result registered;
    final RuntimeActorReference actor;
    final CanonicalInitialPlayerLocationRequest placement;
    try {
      registered = requireServing(target, null, current, deadline);
      var selected = roster.read(attempt, join, login, current);
      var request = runtimeRequest(target, account, selected);
      actor = actors.read(request, deadline);
      requireActor(request, selected, actor);
      placement = OrdinaryDevPreseededPlacementRequest.build(target, actor);
      requireServing(target, registered, current, deadline);
    } catch (RuntimeException unread) {
      // Every step up to here only reads, so the player may simply log in again.
      attempt.preparationHadNoEffects();
      throw unread;
    }
    // Placement repeats exactly for one assignment, so a lost reply is answered by the same call.
    var applied = world.placeInitialPlayer(placement, deadline);
    var retained = world.readInitialPlayerLocation(placement, deadline);
    requireApplied(applied, retained);
    var region = regions.resolve(placement, deadline);
    requireRegion(registered, retained, region);
    requireServing(target, registered, current, deadline);
    var location = world.readCurrentPlacedPlayerLocation(placement, deadline);
    if (!location
        .getOperationalRegionUuid()
        .equals(region.observation().getOperationalRegionUuid())) throw unavailable();
    long room = Long.parseLong(location.getRoomInstance().getRoomInstanceId().substring(2));
    var place =
        new net.firedevops.firemud.gamesession.region.PostgresRegionCommands.Placement(
            actor.corePayload().getDisplayName(),
            room,
            location.getLocationVersion(),
            location.getLifecycleEpoch());
    var prepared =
        provisional.prepare(
            attempt, join, login, current, placement, region, registered.identity(), deadline);
    return new OrdinaryGameplayAdmissionOwner.PreparedOriginal(
        prepared.decision(),
        prepared.placement(),
        prepared.regionInstallation(),
        room,
        prepared.capacityRequest(),
        place);
  }

  static Deadline deadline(long tokenExpirySeconds, Instant joinExpiry, Clock clock) {
    long expiry =
        Math.min(Math.multiplyExact(tokenExpirySeconds, 1000L), joinExpiry.toEpochMilli());
    long remaining = Math.max(0, Math.subtractExact(expiry, clock.millis()));
    var ambient = Context.current().getDeadline();
    return ambient == null
        ? Deadline.after(remaining, TimeUnit.MILLISECONDS)
        : OperationDeadline.capGrpcDeadline(ambient, remaining, TimeUnit.MILLISECONDS);
  }

  static ReadPreseededActorRuntimeReferenceRequest runtimeRequest(
      CanonicalPlayableTarget target,
      java.util.UUID account,
      VerifiedPreseededAssignment selected) {
    var source = Objects.requireNonNull(selected).target();
    if (!account.equals(selected.canonicalAccountUuid())
        || !"playable-dev".equals(target.targetNamespace())
        || !"SHARED".equals(target.playableStateScope())
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || source.getEntryPolicy()
            != CanonicalGameplayRosterEntryPolicy.CANONICAL_ROSTER_ENTRY_POLICY_PRESEEDED_ONLY
        || source.getPlayableStateScope() != PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED
        || !target.canonicalTenantId().toString().equals(source.getTenantUuid())
        || !target.realmId().toString().equals(source.getRealmUuid())
        || !target.worldSlug().equals(source.getWorldSlug())
        || !target.realmSlug().equals(source.getRealmSlug())
        || !target.canonicalGameInstanceId().toString().equals(source.getGameInstanceUuid())
        || !target.canonicalVersionId().toString().equals(source.getCanonicalVersionUuid())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(source.getPlayableStateNamespaceUuid())
        || target.catalogRevision() != source.getCatalogRevision()
        || target.pointerVersion() != source.getPointerVersion()
        || target.activeWorldEpoch() != source.getActiveWorldEpoch()
        || !target
            .admissionPointerSnapshotDigest()
            .equals(source.getAdmissionPointerSnapshotDigest())
        || !target.ownerProofDigest().equals("sha256:" + source.getPublishedOwnerProofDigest())
        || !source.getPublishedPolicyDigest().matches("[0-9a-f]{64}")
        || !selected.intentDigest().matches("[0-9a-f]{64}")) {
      throw unavailable();
    }
    var expected =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(source.getTenantUuid())
            .setRealmUuid(source.getRealmUuid())
            .setWorldSlug(source.getWorldSlug())
            .setRealmSlug(source.getRealmSlug())
            .setGameInstanceId(source.getGameInstanceUuid())
            .setCatalogRevision(source.getCatalogRevision())
            .setCanonicalVersionUuid(source.getCanonicalVersionUuid())
            .setFrozenPolicyDigest(source.getPublishedPolicyDigest())
            .setPlayableStateNamespaceUuid(source.getPlayableStateNamespaceUuid())
            .setPublishedReleaseBundleRef(source.getPublishedReleaseBundleRef())
            .setPlayableStateScope(source.getPlayableStateScope());
    return ReadPreseededActorRuntimeReferenceRequest.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid(selected.assignmentOperationId().toString())
        .setCanonicalAccountUuid(account.toString())
        .setCharacterUuid(selected.selectedCharacterUuid().toString())
        .setIntentDigest(selected.intentDigest())
        .setExpectedTarget(expected)
        .build();
  }

  static void requireActor(
      ReadPreseededActorRuntimeReferenceRequest request,
      VerifiedPreseededAssignment selected,
      RuntimeActorReference actor) {
    if (actor == null
        || !"playable-dev".equals(actor.workloadNamespace())
        || !request.getExpectedTarget().equals(actor.target())
        || actor.target().hasFixturePolicySeal()
        || !selected.assignmentOperationId().equals(actor.assignmentUuid())
        || !selected.canonicalAccountUuid().equals(actor.canonicalAccountUuid())
        || !selected.selectedCharacterUuid().equals(actor.characterUuid())
        || !selected.intentDigest().equals(actor.intentDigest())
        || !selected
            .target()
            .getPublishedOwnerProofDigest()
            .equals(actor.publishedOwnerProofDigest())) throw unavailable();
  }

  static void requireApplied(
      CanonicalInitialPlayerLocationResponse applied,
      CanonicalInitialPlayerLocationResponse retained) {
    if (applied == null
        || !applied.equals(retained)
        || applied.getOutcome()
            != CanonicalInitialPlayerLocationOutcome
                .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED) {
      throw unavailable();
    }
  }

  static void requireRegion(
      Result registered, CanonicalInitialPlayerLocationResponse retained, ResolvedRegion region) {
    var lifecycle = registered.lifecycle();
    var assignment = region.lifecycleAssignment();
    var expectedRequest = lifecycle.request();
    var actualRequest = assignment.request();
    var normalized =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            actualRequest.schemaVersion(),
            expectedRequest.readRequestId(),
            actualRequest.targetNamespace(),
            actualRequest.canonicalTenantId(),
            actualRequest.worldSlug(),
            actualRequest.canonicalGameInstanceId(),
            actualRequest.playableStateNamespaceId(),
            actualRequest.playableStateScope(),
            actualRequest.publicProduction(),
            actualRequest.controlPlaneRequestId(),
            actualRequest.canonicalVersionId(),
            actualRequest.expectedDescriptorRequestDigest(),
            actualRequest.expectedDescriptorResultDigest(),
            actualRequest.expectedReleaseAttestationDigest());
    if (region.runOwnedFixture()
        || !retained.equals(region.observation().getPlacementResult())
        || !expectedRequest.equals(normalized)
        || !retained
            .getPrivateRuntimeRoomKey()
            .equals(Long.toString(lifecycle.runtimeRoomInstanceId()))
        || !retained
            .getStartLocation()
            .getRoomTemplateUuid()
            .equals(lifecycle.startLocation().roomTemplateId().toString())
        || !region
            .operationalRegionId()
            .equals(
                lifecycle.operationalRegionAssignments().get(region.canonicalRegionInstanceId()))
        || assignment.lifecycleEpoch() != lifecycle.lifecycleEpoch()
        || assignment.lifecycleRowVersion() != lifecycle.rowVersion()
        || !assignment.captureId().equals(lifecycle.captureId())
        || !assignment.graphSha256().equals(lifecycle.graphSha256())
        || !assignment.preparationInputDigest().equals(lifecycle.preparationInputDigest()))
      throw unavailable();
  }

  private Result requireServing(
      CanonicalPlayableTarget target, Result expected, BooleanSupplier current, Deadline deadline) {
    if (deadline.isExpired() || !current.getAsBoolean()) throw unavailable();
    var actual = firstWalk.requireServing(target, deadline);
    if (expected != null
        && (!expected.identity().equals(actual.identity())
            || !sameActivation(expected.lifecycle(), actual.lifecycle()))) throw unavailable();
    if (deadline.isExpired() || !current.getAsBoolean()) throw unavailable();
    return actual;
  }

  /** Two reads carry their own request ids, so only the World facts are compared. */
  private static boolean sameActivation(
      WorldCanonicalInstanceLifecycleEvidence expected,
      WorldCanonicalInstanceLifecycleEvidence actual) {
    return expected.lifecycleEpoch() == actual.lifecycleEpoch()
        && expected.rowVersion() == actual.rowVersion()
        && expected.runtimeRoomInstanceId() == actual.runtimeRoomInstanceId()
        && Objects.equals(expected.captureId(), actual.captureId())
        && Objects.equals(expected.graphSha256(), actual.graphSha256())
        && Objects.equals(expected.startLocation(), actual.startLocation());
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary admission preparation unavailable");
  }

  @Override
  public boolean settledWithoutAdmission(UUID transitionId) {
    return provisional.settledWithoutAdmission(transitionId);
  }
}
