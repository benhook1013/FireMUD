package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.ByteString;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.entity.CanonicalPlayerCreatedRuntimeReferenceEvidence;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorOrigin;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialPlayerLocationRepository.Outcome;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialPlayerLocationRepository.RegionResult;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialPlayerLocationRepository.Result;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationLifecycleConsequence;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRoom;

/**
 * Closed disjoint-origin codec for the unregistered World initial-player-location owner boundary.
 */
final class CanonicalInitialPlayerLocationGrpcCodec {
  static final int SCHEMA_VERSION = 1;
  static final int CREATED_SCHEMA_VERSION = 2;
  static final int FIXTURE_SCHEMA_VERSION = 3;
  static final int MAX_REQUEST_BYTES = 16 * 1024;
  static final int MAX_REGION_REQUEST_BYTES = 16 * 1024;
  static final int MAX_REGION_RESPONSE_BYTES = 8 * 1024;
  static final int MAX_LIFECYCLE_REQUEST_BYTES = 4 * 1024;
  private static final int MAX_RELEASE_REF_LENGTH = 128;
  private static final Pattern RAW_SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern PREFIXED_SHA256 = Pattern.compile("sha256:[0-9a-f]{64}");

  private CanonicalInitialPlayerLocationGrpcCodec() {}

  static Selection fromRequest(CanonicalInitialPlayerLocationRequest request) {
    return fromRequest(request, MAX_REQUEST_BYTES);
  }

  static Selection fromRegionRequest(CanonicalInitialPlayerLocationRequest request) {
    return fromRequest(request, MAX_REGION_REQUEST_BYTES);
  }

  private static Selection fromRequest(
      CanonicalInitialPlayerLocationRequest request, int maximumRequestBytes) {
    if (request == null
        || request.getSerializedSize() > maximumRequestBytes
        || request.getSchemaVersion() < SCHEMA_VERSION
        || request.getSchemaVersion() > FIXTURE_SCHEMA_VERSION
        || !request.getUnknownFields().asMap().isEmpty()
        || !request.hasExpectedTarget()
        || !request.getExpectedTarget().getUnknownFields().asMap().isEmpty()) {
      throw invalid("a complete closed initial-location request is required");
    }

    var target = request.getExpectedTarget();
    UUID tenantId = uuid(target.getCanonicalTenantUuid(), "canonical_tenant_uuid");
    UUID realmId = uuid(target.getRealmUuid(), "realm_uuid");
    UUID gameInstanceId = uuid(target.getGameInstanceId(), "game_instance_id");
    UUID versionId = uuid(target.getCanonicalVersionUuid(), "canonical_version_uuid");
    UUID namespaceId =
        uuid(target.getPlayableStateNamespaceUuid(), "playable_state_namespace_uuid");
    if (!RealmEntryPolicy.isCanonicalSlug(target.getWorldSlug())
        || !RealmEntryPolicy.isCanonicalSlug(target.getRealmSlug())) {
      throw invalid("world_slug and realm_slug must be canonical selectors");
    }
    if (target.getCatalogRevision() <= 0
        || target.getPlayableStateScope()
            != net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                .PLAYABLE_STATE_SCOPE_SHARED) {
      throw invalid("a positive catalog revision and SHARED target are required");
    }
    rawDigest(target.getFrozenPolicyDigest(), "frozen_policy_digest");
    if (request.getSchemaVersion() == FIXTURE_SCHEMA_VERSION) {
      var seal = target.getFixturePolicySeal();
      if (!target.hasFixturePolicySeal()
          || !target.getPublishedReleaseBundleRef().isEmpty()
          || !seal.getUnknownFields().asMap().isEmpty()) {
        throw invalid("schema 3 requires only the exact fixture policy seal");
      }
      uuid(seal.getOperationUuid(), "fixture_policy_seal.operation_uuid");
      String evidenceDigest =
          prefixedDigest(seal.getEvidenceDigest(), "fixture_policy_seal.evidence_digest");
      if (!evidenceDigest.substring("sha256:".length()).equals(target.getFrozenPolicyDigest())) {
        throw invalid("fixture policy seal and frozen policy digest differ");
      }
    } else {
      if (target.hasFixturePolicySeal()) {
        throw invalid("published placement prohibits a fixture policy seal");
      }
      boundedText(
          target.getPublishedReleaseBundleRef(),
          "published_release_bundle_ref",
          MAX_RELEASE_REF_LENGTH);
    }

    PlayerCreatedActorOrigin createdOrigin = null;
    UUID assignmentId = null;
    String assignmentIntentDigest = null;
    if (request.getSchemaVersion() != CREATED_SCHEMA_VERSION) {
      if (request.hasPlayerCreatedOrigin()) {
        throw invalid("PRESEEDED placement prohibits a creation origin");
      }
      assignmentId = uuid(request.getAssignmentUuid(), "assignment_uuid");
      assignmentIntentDigest =
          rawDigest(request.getAssignmentIntentDigest(), "assignment_intent_digest");
    } else {
      if (!request.hasPlayerCreatedOrigin()
          || !request.getAssignmentUuid().isEmpty()
          || !request.getAssignmentIntentDigest().isEmpty()) {
        throw invalid("schema 2 requires only the original creation origin");
      }
      createdOrigin =
          CanonicalPlayerCreatedRuntimeReferenceEvidence.requireOrigin(
              request.getPlayerCreatedOrigin());
    }
    String admissionRequestDigest =
        rawDigest(request.getInitialAdmissionRequestDigest(), "initial_admission_request_digest");
    String terminalProofDigest =
        prefixedDigest(request.getTerminalProofDigest(), "terminal_proof_digest");
    boundedText(request.getInitialAdmissionRequestId(), "initial_admission_request_id", 128);
    if (request.getActiveLifecycleEpoch() <= 0
        || request.getCommittedPointerVersion() != 1
        || request.getAuditEventId() <= 0) {
      throw invalid("the exact positive ACTIVE epoch, first pointer, and audit id are required");
    }

    return new Selection(
        uuid(request.getPlacementOperationUuid(), "placement_operation_uuid"),
        target,
        tenantId,
        realmId,
        target.getWorldSlug(),
        target.getRealmSlug(),
        gameInstanceId,
        target.getCatalogRevision(),
        versionId,
        target.getFrozenPolicyDigest(),
        namespaceId,
        target.getPlayableStateScope().name().substring("PLAYABLE_STATE_SCOPE_".length()),
        target.getPublishedReleaseBundleRef(),
        uuid(request.getCanonicalAccountUuid(), "canonical_account_uuid"),
        uuid(request.getCharacterUuid(), "character_uuid"),
        assignmentId,
        assignmentIntentDigest,
        uuid(request.getInitialAdmissionHoldUuid(), "initial_admission_hold_uuid"),
        uuid(request.getInitialAdmissionHoldFence(), "initial_admission_hold_fence"),
        request.getInitialAdmissionRequestId(),
        admissionRequestDigest,
        request.getActiveLifecycleEpoch(),
        terminalProofDigest,
        request.getCommittedPointerVersion(),
        request.getAuditEventId(),
        createdOrigin);
  }

  static CanonicalInitialPlayerLocationResponse toResponse(Selection selection, Result result) {
    Objects.requireNonNull(selection, "selection");
    Objects.requireNonNull(result, "result");
    if (!result.retained()
        || result.requestDigest() == null
        || !PREFIXED_SHA256.matcher(result.requestDigest()).matches()
        || result.resultDigest() == null
        || !PREFIXED_SHA256.matcher(result.resultDigest()).matches()
        || result.outcome() == Outcome.UNREGISTERED) {
      throw new IllegalStateException("A retained APPLIED or CONFLICT World result is required");
    }

    var response =
        CanonicalInitialPlayerLocationResponse.newBuilder()
            .setSchemaVersion(selection.schemaVersion())
            .setPlacementOperationUuid(selection.placementOperationId().toString())
            .setRequestDigest(result.requestDigest())
            .setCanonicalAccountUuid(selection.canonicalAccountId().toString())
            .setCharacterUuid(selection.characterId().toString())
            .setResultDigest(result.resultDigest());
    if (selection.playerCreatedOrigin() == null) {
      response
          .setAssignmentUuid(selection.assignmentId().toString())
          .setAssignmentIntentDigest(selection.assignmentIntentDigest());
    } else {
      response.setPlayerCreatedOrigin(selection.playerCreatedOrigin());
    }
    if (selection.runOwnedFixture()) {
      response.setFixturePolicySeal(selection.expectedTarget().getFixturePolicySeal());
    }
    if (result.outcome() == Outcome.APPLIED) {
      if (result.startLocation() == null
          || result.runtimeRoomInstanceId() == null
          || !selection.canonicalTenantId().equals(result.startLocation().tenantId())
          || !selection.canonicalVersionId().equals(result.startLocation().versionId())
          || result.runtimeRoomInstanceId() <= 0) {
        throw new IllegalStateException(
            "Applied World result lacks its exact retained ROOM binding");
      }
      response
          .setOutcome(
              CanonicalInitialPlayerLocationOutcome
                  .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED)
          .setStartLocation(
              CanonicalInitialPlayerLocationRoom.newBuilder()
                  .setCanonicalTenantUuid(result.startLocation().tenantId().toString())
                  .setCanonicalVersionUuid(result.startLocation().versionId().toString())
                  .setRoomTemplateUuid(result.startLocation().roomTemplateId().toString())
                  .build())
          .setPrivateRuntimeRoomKey(Long.toString(result.runtimeRoomInstanceId()));
    } else if (result.outcome() == Outcome.CONFLICT) {
      if (result.conflictCode() == null
          || result.startLocation() != null
          || result.runtimeRoomInstanceId() != null) {
        throw new IllegalStateException("Conflicting World result has an invalid retained shape");
      }
      response
          .setOutcome(
              CanonicalInitialPlayerLocationOutcome
                  .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_CONFLICT)
          .setConflictCode(result.conflictCode());
    } else {
      throw new IllegalStateException("Unsupported World initial-location outcome");
    }
    return response.build();
  }

  static CanonicalInitialPlayerLocationRegionResponse toRegionResponse(
      Selection selection, RegionResult result) {
    Objects.requireNonNull(selection, "selection");
    Objects.requireNonNull(result, "result");
    var placement = toResponse(selection, result.placementResult());
    var response =
        CanonicalInitialPlayerLocationRegionResponse.newBuilder()
            .setPlacementResult(placement)
            .setExpectedTarget(selection.expectedTarget())
            .setCanonicalRegionInstanceUuid(result.canonicalRegionInstanceId().toString())
            .setOperationalRegionUuid(result.operationalRegionId().toString())
            .setPrivateWorldInstanceKey(result.privateWorldInstanceKey())
            .setObservedRuntimeRoomKey(result.runtimeRoomInstanceKey());
    if (selection.runOwnedFixture()) {
      var fixture = result.fixtureLifecycleEvidence();
      if (fixture == null
          || fixture.lifecycleEpoch() != selection.activeLifecycleEpoch()
          || !fixture
              .fixtureProvenanceDigest()
              .equals(selection.expectedTarget().getFixturePolicySeal().getEvidenceDigest())
          || !regionTargetMatches(selection, fixture.request())) {
        throw new IllegalStateException(
            "Current World fixture region differs from its exact target");
      }
      return response
          .setSchemaVersion(2)
          .setFixtureLifecycleEvidence(ByteString.copyFrom(fixture.canonicalBytes()))
          .build();
    }
    var lifecycle = result.lifecycleEvidence();
    WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest = lifecycle.request();
    byte[] lifecycleRequestBytes = lifecycleRequest.canonicalBytes();
    long placementRoomKey;
    try {
      placementRoomKey = Long.parseLong(placement.getPrivateRuntimeRoomKey());
    } catch (NumberFormatException invalid) {
      throw new IllegalStateException("Applied placement has an invalid private room key", invalid);
    }
    if (placement.getOutcome()
            != CanonicalInitialPlayerLocationOutcome
                .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED
        || placementRoomKey != result.runtimeRoomInstanceKey()
        || result.lifecycleEvidence().runtimeRoomInstanceId() != result.runtimeRoomInstanceKey()
        || !result.placementResult().startLocation().equals(lifecycle.startLocation())
        || !"ACTIVE".equals(lifecycle.lifecycleStatus())
        || lifecycle.lifecycleEpoch() != selection.activeLifecycleEpoch()
        || !regionTargetMatches(selection, lifecycleRequest)
        || lifecycleRequestBytes.length > MAX_LIFECYCLE_REQUEST_BYTES
        || result.canonicalRegionInstanceId().equals(new UUID(0L, 0L))
        || result.operationalRegionId().equals(new UUID(0L, 0L))
        || !result
            .operationalRegionId()
            .equals(
                lifecycle.operationalRegionAssignments().get(result.canonicalRegionInstanceId()))) {
      throw new IllegalStateException(
          "Current World initial-location region evidence differs from the retained target or room");
    }
    var consequence =
        CanonicalInitialPlayerLocationLifecycleConsequence.newBuilder()
            .setCanonicalRequestBytes(ByteString.copyFrom(lifecycleRequestBytes))
            .setLifecycleStatus(lifecycle.lifecycleStatus())
            .setLifecycleEpoch(lifecycle.lifecycleEpoch())
            .setRowVersion(lifecycle.rowVersion())
            .setCaptureUuid(lifecycle.captureId().toString())
            .setGraphSha256(lifecycle.graphSha256())
            .setPreparationInputDigest(lifecycle.preparationInputDigest())
            .build();
    return response.setSchemaVersion(SCHEMA_VERSION).setLifecycle(consequence).build();
  }

  private static boolean regionTargetMatches(
      Selection selection, WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest) {
    return lifecycleRequest.canonicalTenantId().equals(selection.canonicalTenantId())
        && lifecycleRequest
            .readRequestId()
            .equals(
                WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(
                    selection.placementOperationId()))
        && lifecycleRequest.canonicalGameInstanceId().equals(selection.canonicalGameInstanceId())
        && lifecycleRequest.playableStateNamespaceId().equals(selection.playableStateNamespaceId())
        && lifecycleRequest.playableStateScope().equals(selection.playableStateScope())
        && lifecycleRequest.worldSlug().equals(selection.worldSlug())
        && lifecycleRequest.canonicalVersionId().equals(selection.canonicalVersionId())
        && lifecycleRequest.publicProduction();
  }

  private static UUID uuid(String value, String field) {
    try {
      UUID parsed = UUID.fromString(value);
      if (!parsed.toString().equals(value) || parsed.equals(new UUID(0L, 0L))) {
        throw invalid(field + " must be canonical non-nil UUID text");
      }
      return parsed;
    } catch (IllegalArgumentException invalid) {
      throw invalid(field + " must be canonical non-nil UUID text", invalid);
    }
  }

  private static String rawDigest(String value, String field) {
    if (!RAW_SHA256.matcher(value).matches()) {
      throw invalid(field + " must be a lowercase SHA-256 digest");
    }
    return value;
  }

  private static String prefixedDigest(String value, String field) {
    if (!PREFIXED_SHA256.matcher(value).matches()) {
      throw invalid(field + " must be a sha256:-prefixed digest");
    }
    return value;
  }

  private static String boundedText(String value, String field, int maxLength) {
    if (value == null
        || value.isBlank()
        || !value.equals(value.trim())
        || value.length() > maxLength
        || value.codePoints().anyMatch(Character::isISOControl)) {
      throw invalid(field + " must be bounded canonical text");
    }
    return value;
  }

  private static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(
        "Invalid World initial-player-location request: " + message);
  }

  private static IllegalArgumentException invalid(String message, Throwable cause) {
    return new IllegalArgumentException(
        "Invalid World initial-player-location request: " + message, cause);
  }

  record Selection(
      UUID placementOperationId,
      net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget
          expectedTarget,
      UUID canonicalTenantId,
      UUID realmId,
      String worldSlug,
      String realmSlug,
      UUID canonicalGameInstanceId,
      long catalogRevision,
      UUID canonicalVersionId,
      String frozenPolicyDigest,
      UUID playableStateNamespaceId,
      String playableStateScope,
      String publishedReleaseBundleRef,
      UUID canonicalAccountId,
      UUID characterId,
      UUID assignmentId,
      String assignmentIntentDigest,
      UUID initialAdmissionHoldId,
      UUID initialAdmissionHoldFence,
      String initialAdmissionRequestId,
      String initialAdmissionRequestDigest,
      long activeLifecycleEpoch,
      String terminalProofDigest,
      long committedPointerVersion,
      long auditEventId,
      PlayerCreatedActorOrigin playerCreatedOrigin) {
    Selection {
      Objects.requireNonNull(placementOperationId, "placementOperationId");
      Objects.requireNonNull(expectedTarget, "expectedTarget");
      Objects.requireNonNull(canonicalTenantId, "canonicalTenantId");
      Objects.requireNonNull(realmId, "realmId");
      Objects.requireNonNull(canonicalGameInstanceId, "canonicalGameInstanceId");
      Objects.requireNonNull(canonicalVersionId, "canonicalVersionId");
      Objects.requireNonNull(playableStateNamespaceId, "playableStateNamespaceId");
      Objects.requireNonNull(canonicalAccountId, "canonicalAccountId");
      Objects.requireNonNull(characterId, "characterId");
      if (playerCreatedOrigin == null) {
        Objects.requireNonNull(assignmentId, "assignmentId");
        Objects.requireNonNull(assignmentIntentDigest, "assignmentIntentDigest");
      } else {
        CanonicalPlayerCreatedRuntimeReferenceEvidence.requireOrigin(playerCreatedOrigin);
        if (assignmentId != null || assignmentIntentDigest != null)
          throw invalid("mixed actor origins");
      }
      Objects.requireNonNull(initialAdmissionHoldId, "initialAdmissionHoldId");
      Objects.requireNonNull(initialAdmissionHoldFence, "initialAdmissionHoldFence");
    }

    boolean runOwnedFixture() {
      return expectedTarget.hasFixturePolicySeal();
    }

    int schemaVersion() {
      if (runOwnedFixture()) return FIXTURE_SCHEMA_VERSION;
      return playerCreatedOrigin == null ? SCHEMA_VERSION : CREATED_SCHEMA_VERSION;
    }
  }
}
