package net.firedevops.firemud.gamesession.service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentOutcome;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorAssignmentClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The installed fixture provisions its own actor through the actual Entity and World owners. */
public final class InstalledFixtureActorPlacement {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final Path authoredRequest;
  private final String runId;
  private final CanonicalPreseededActorAssignmentClient entity;
  private final CanonicalInitialPlayerLocationClient world;
  private final CanonicalInitialPlayerLocationRegionResolver regions;

  public InstalledFixtureActorPlacement(
      Path authoredRequest,
      String runId,
      CanonicalPreseededActorAssignmentClient entity,
      CanonicalInitialPlayerLocationClient world,
      CanonicalInitialPlayerLocationRegionResolver regions) {
    this.authoredRequest = Objects.requireNonNull(authoredRequest);
    this.runId = Objects.requireNonNull(runId);
    this.entity = Objects.requireNonNull(entity);
    this.world = Objects.requireNonNull(world);
    this.regions = Objects.requireNonNull(regions);
  }

  /** This caller runs only after the live connection completes its protected JOIN. */
  public CanonicalInitialPlayerLocationRequest placeAfterJoin(
      CanonicalGameplayLoginResult login, CanonicalPlayableTarget target) {
    UUID account = login.evidence().accountId();
    var assignment = readAssignmentIntent(target.targetNamespace());
    var expected = assignment.getExpectedTarget();
    if (!assignment.getCanonicalAccountUuid().equals(account.toString())
        || !expected.getCanonicalTenantUuid().equals(target.canonicalTenantId().toString())
        || !expected.getRealmUuid().equals(target.realmId().toString())
        || !expected.getWorldSlug().equals(target.worldSlug())
        || !expected.getRealmSlug().equals(target.realmSlug())
        || !expected.getGameInstanceId().equals(target.canonicalGameInstanceId().toString())
        || !expected
            .getPlayableStateNamespaceUuid()
            .equals(target.playableStateNamespaceId().toString())
        || !expected.getCanonicalVersionUuid().equals(target.canonicalVersionId().toString())
        || expected.getCatalogRevision() != target.catalogRevision()
        || !target
            .initialAdmissionRequestId()
            .equals("run-owned-fixture-" + expected.getFixturePolicySeal().getOperationUuid())
        || !"SHARED".equals(target.playableStateScope())
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())) {
      throw unavailable();
    }
    var actor = entity.assign(assignment);
    if (actor.getOutcome()
        != PreseededActorAssignmentOutcome.PRESEEDED_ACTOR_ASSIGNMENT_OUTCOME_ASSIGNED) {
      throw unavailable();
    }
    UUID operation =
        UUID.nameUUIDFromBytes(
            ("firemud:installed-fixture-placement/v1:" + actor.getAssignmentUuid())
                .getBytes(StandardCharsets.US_ASCII));
    var placementRequest =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setSchemaVersion(3)
            .setPlacementOperationUuid(operation.toString())
            .setExpectedTarget(expected)
            .setCanonicalAccountUuid(account.toString())
            .setCharacterUuid(actor.getCharacterUuid())
            .setAssignmentUuid(actor.getAssignmentUuid())
            .setAssignmentIntentDigest(actor.getIntentDigest())
            .setInitialAdmissionHoldUuid(target.holdId().toString())
            .setInitialAdmissionHoldFence(target.holdFence().toString())
            .setInitialAdmissionRequestId(target.initialAdmissionRequestId())
            .setInitialAdmissionRequestDigest(target.initialAdmissionRequestDigest())
            .setActiveLifecycleEpoch(target.activeWorldEpoch())
            .setTerminalProofDigest(target.ownerProofDigest())
            .setCommittedPointerVersion(target.pointerVersion())
            .setAuditEventId(target.auditEventId())
            .build();
    var placement = world.placeInitialPlayer(placementRequest);
    if (placement.getOutcome()
        != CanonicalInitialPlayerLocationOutcome
            .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED) {
      throw unavailable();
    }
    // The installed qualification includes the byte-identical replay of the original operation.
    if (!placement.equals(world.placeInitialPlayer(placementRequest))) {
      throw unavailable();
    }
    var current = regions.resolve(placementRequest);
    if (!current.runOwnedFixture()
        || !placement.equals(current.observation().getPlacementResult())) {
      throw unavailable();
    }
    return placementRequest;
  }

  /**
   * Reads the exact current position created by this fixture before attempting player admission.
   */
  public CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion readCurrentPlacement(
      CanonicalInitialPlayerLocationRequest placementRequest) {
    var current = regions.resolve(placementRequest);
    if (!current.runOwnedFixture()) throw unavailable();
    return current;
  }

  private AssignPreseededActorRequest readAssignmentIntent(String namespace) {
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            authoredRequest, 16 * 1024, InstalledFixtureActorPlacement::unavailable);
    try {
      JsonNode intent = JSON.readTree(bytes);
      if (!"firemud.run-owned-preseeded-actor-assignment.v4".equals(requiredText(intent, "schema"))
          || !"INSTALLED_FIXTURE_PRESEEDED_ACTOR_ASSIGNMENT".equals(requiredText(intent, "action"))
          || !runId.equals(requiredText(intent, "runId"))
          || !runId.equals(requiredText(intent, "composeProjectName"))
          || !namespace.equals(requiredText(intent, "trustedGameSessionNamespace"))) {
        throw unavailable();
      }
      JsonNode target = intent.get("expectedTarget");
      JsonNode core = intent.get("corePayload");
      JsonNode seal = target == null ? null : target.get("fixturePolicySeal");
      JsonNode revision = target == null ? null : target.get("catalogRevision");
      if (revision == null
          || !revision.isIntegralNumber()
          || !revision.canConvertToLong()
          || target.has("publishedReleaseBundleRef")
          || !"PLAYER".equals(requiredText(core, "actorKind"))
          || !"PLAYABLE_STATE_SCOPE_SHARED".equals(requiredText(target, "playableStateScope"))) {
        throw unavailable();
      }
      return AssignPreseededActorRequest.newBuilder()
          .setSchemaVersion(2)
          .setAssignmentUuid(requiredText(intent, "assignmentUuid"))
          .setCanonicalAccountUuid(requiredText(intent, "canonicalAccountUuid"))
          .setMutationIntentDigest(requiredText(intent, "intentDigest"))
          .setCorePayload(
              PreseededActorAssignmentCorePayload.newBuilder()
                  .setActorKind(CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                  .setDisplayName(requiredText(core, "displayName")))
          .setExpectedTarget(
              PreseededActorAssignmentExpectedTarget.newBuilder()
                  .setCanonicalTenantUuid(requiredText(target, "canonicalTenantUuid"))
                  .setRealmUuid(requiredText(target, "realmUuid"))
                  .setWorldSlug(requiredText(target, "worldSlug"))
                  .setRealmSlug(requiredText(target, "realmSlug"))
                  .setGameInstanceId(requiredText(target, "gameInstanceId"))
                  .setCatalogRevision(revision.longValue())
                  .setCanonicalVersionUuid(requiredText(target, "canonicalVersionUuid"))
                  .setFrozenPolicyDigest(requiredText(target, "frozenPolicyDigest"))
                  .setPlayableStateNamespaceUuid(requiredText(target, "playableStateNamespaceUuid"))
                  .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
                  .setFixturePolicySeal(
                      PreseededActorAssignmentFixturePolicySeal.newBuilder()
                          .setOperationUuid(requiredText(seal, "operationUuid"))
                          .setEvidenceDigest(requiredText(seal, "evidenceDigest"))))
          .build();
    } catch (JacksonException invalid) {
      throw unavailable();
    }
  }

  private static String requiredText(JsonNode value, String field) {
    JsonNode entry = value == null ? null : value.get(field);
    if (entry == null || !entry.isTextual() || entry.asString().isEmpty()) throw unavailable();
    return entry.asString();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact installed actor placement is unavailable");
  }
}
