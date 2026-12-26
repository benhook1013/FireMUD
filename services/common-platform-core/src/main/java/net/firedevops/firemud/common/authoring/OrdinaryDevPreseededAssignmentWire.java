package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;

/** Pure wire validation shared by Account's retained operator order and the Entity receiver. */
public final class OrdinaryDevPreseededAssignmentWire {
  /**
   * Closed schema: six UUIDs, two 64-character slugs, a 255-UTF-16-unit opaque game instance
   * identifier, two digests, a 100-code-point name, a 1024-UTF-16-unit release reference, and
   * bounded scalar/field framing. Even the receipt repeats only one request and adds an actor UUID,
   * four digests, and a counter.
   */
  public static final int MAX_WIRE_BYTES = 16 * 1024;

  private OrdinaryDevPreseededAssignmentWire() {}

  /** The original published PRESEEDED v4 intent preimage, not the protobuf transport bytes. */
  public static byte[] canonicalIntent(AssignPreseededActorRequest request) {
    byte[] preimage = intentPreimage(request);
    if (!DevOperatorAction.sha256(preimage).equals("sha256:" + request.getMutationIntentDigest()))
      throw invalid();
    return preimage;
  }

  /** Builds a digest only from a fully shaped owner-produced request with no prior digest. */
  public static AssignPreseededActorRequest bindIntent(AssignPreseededActorRequest original) {
    if (original == null || !original.getMutationIntentDigest().isEmpty()) throw invalid();
    var request =
        original.toBuilder()
            .setMutationIntentDigest(
                DevOperatorAction.sha256(intentPreimage(original)).substring(7))
            .build();
    canonicalIntent(request);
    return request;
  }

  private static byte[] intentPreimage(AssignPreseededActorRequest request) {
    if (request == null
        || request.getSerializedSize() > MAX_WIRE_BYTES
        || request.getSchemaVersion() != 1
        || !request.hasExpectedTarget()
        || !request.hasCorePayload()
        || !request.getUnknownFields().asMap().isEmpty()) {
      throw invalid();
    }
    var target = request.getExpectedTarget();
    var core = request.getCorePayload();
    if (target.hasFixturePolicySeal()
        || !target.getUnknownFields().asMap().isEmpty()
        || !core.getUnknownFields().asMap().isEmpty()
        || target.getPlayableStateScope() != PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED
        || core.getActorKind()
            != CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER
        || target.getCatalogRevision() <= 0
        || !target.getWorldSlug().matches("[a-z0-9][a-z0-9-]{0,63}")
        || !target.getRealmSlug().matches("[a-z0-9][a-z0-9-]{0,63}")
        || !boundedText(target.getGameInstanceId(), 255)
        || !rawDigest(target.getFrozenPolicyDigest())
        || !boundedText(target.getPublishedReleaseBundleRef(), 1024)
        || !boundedText(core.getDisplayName(), 200)
        || core.getDisplayName().codePointCount(0, core.getDisplayName().length()) > 100) {
      throw invalid();
    }
    byte[] preimage =
        frame(
            "firemud.entity.preseeded-actor-assignment.v4",
            uuid(request.getAssignmentUuid()).toString(),
            uuid(request.getCanonicalAccountUuid()).toString(),
            "PLAYER",
            core.getDisplayName(),
            uuid(target.getCanonicalTenantUuid()).toString(),
            uuid(target.getRealmUuid()).toString(),
            target.getWorldSlug(),
            target.getRealmSlug(),
            target.getGameInstanceId(),
            Long.toString(target.getCatalogRevision()),
            uuid(target.getCanonicalVersionUuid()).toString(),
            target.getFrozenPolicyDigest(),
            uuid(target.getPlayableStateNamespaceUuid()).toString(),
            target.getPublishedReleaseBundleRef(),
            "SHARED",
            "PRESEEDED_ONLY");
    return preimage;
  }

  /** Account uses both retained preimage and exact parsed owner request before issuing custody. */
  public static void requireAction(
      DevOperatorAction action, byte[] canonicalRequest, AssignPreseededActorRequest request) {
    byte[] actual = canonicalIntent(request);
    action.requireRequestBytes(actual);
    if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED
        || !action.targetOperationId().toString().equals(request.getAssignmentUuid())
        || !action.targetAccountId().toString().equals(request.getCanonicalAccountUuid())
        || !action
            .tenantId()
            .toString()
            .equals(request.getExpectedTarget().getCanonicalTenantUuid())
        || !action
            .targetVersionId()
            .toString()
            .equals(request.getExpectedTarget().getCanonicalVersionUuid())
        || !Arrays.equals(canonicalRequest, actual)) {
      throw invalid();
    }
  }

  /** Genuine Account caller must still authenticate the Entity transport independently. */
  public static byte[] committedReceipt(
      DevOperatorGrant grant,
      byte[] canonicalRequest,
      AssignPreseededActorRequest expected,
      OrdinaryDevPreseededActorAssignmentReceipt receipt) {
    return committedReceipt(grant.action(), grant.digest(), canonicalRequest, expected, receipt);
  }

  /** Verify immutable Account-settled receipt with an independently retained grant digest only. */
  public static byte[] committedReceipt(
      DevOperatorAction action,
      String originalGrantDigest,
      byte[] canonicalRequest,
      AssignPreseededActorRequest expected,
      OrdinaryDevPreseededActorAssignmentReceipt receipt) {
    requireAction(action, canonicalRequest, expected);
    if (originalGrantDigest == null
        || !originalGrantDigest.matches("sha256:[0-9a-f]{64}")
        || receipt == null
        || receipt.getSerializedSize() > MAX_WIRE_BYTES
        || receipt.getSchemaVersion() != 1
        || !receipt.getUnknownFields().asMap().isEmpty()
        || !receipt.hasIntent()
        || !receipt.getIntent().equals(expected)
        || !originalGrantDigest.equals(receipt.getOriginalGrantDigest())
        || !rawDigest(receipt.getPublishedOwnerProofDigest())
        || !rawDigest(receipt.getAccountStagingEvidenceDigest())
        || !rawDigest(receipt.getAccountAuthoritySnapshotDigest())
        || receipt.getMembershipAuthorityGeneration() <= 0) {
      throw invalid();
    }
    uuid(receipt.getCharacterUuid());
    return receipt.toByteArray();
  }

  /** Entity's exact outcome under the original order; anything incomplete is refused as invalid. */
  public static DevOperatorTerminal terminal(
      DevOperatorGrant grant,
      byte[] canonicalRequest,
      AssignPreseededActorRequest expected,
      OrdinaryDevPreseededActorAssignmentOutcome outcome) {
    if (outcome == null
        || outcome.getSerializedSize() > MAX_WIRE_BYTES
        || outcome.getSchemaVersion() != 1
        || !outcome.getUnknownFields().asMap().isEmpty()) {
      throw invalid();
    }
    return switch (outcome.getResultCase()) {
      case COMMITTED ->
          new DevOperatorTerminal(
              grant.action(),
              DevOperatorCustody.Outcome.COMMITTED,
              committedReceipt(grant, canonicalRequest, expected, outcome.getCommitted()));
      case REFUSED -> {
        var refused = outcome.getRefused();
        requireAction(grant.action(), canonicalRequest, expected);
        if (refused.getSchemaVersion() != 1
            || !refused.getUnknownFields().asMap().isEmpty()
            || !refused.hasIntent()
            || !refused.getIntent().equals(expected)
            || !grant.digest().equals(refused.getOriginalGrantDigest())
            || grant.validBeforeEpochMillis() != refused.getExpiredGrantEpochMillis()) {
          throw invalid();
        }
        yield new DevOperatorTerminal(
            grant.action(), DevOperatorCustody.Outcome.NOT_APPLIED, refused.toByteArray());
      }
      case RESULT_NOT_SET -> throw invalid();
    };
  }

  private static byte[] frame(String... fields) {
    try {
      var bytes = new ByteArrayOutputStream();
      try (var output = new DataOutputStream(bytes)) {
        for (String field : fields) {
          byte[] value = field.getBytes(StandardCharsets.UTF_8);
          output.writeInt(value.length);
          output.write(value);
        }
      }
      return bytes.toByteArray();
    } catch (IOException impossible) {
      throw new IllegalStateException("Unable to encode assignment intent", impossible);
    }
  }

  private static UUID uuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value) || new UUID(0, 0).equals(uuid)) {
      throw invalid();
    }
    return uuid;
  }

  private static boolean rawDigest(String value) {
    return value != null && value.matches("[0-9a-f]{64}");
  }

  private static boolean boundedText(String value, int limit) {
    return value != null
        && !value.isBlank()
        && value.equals(value.trim())
        && value.length() <= limit
        && value
            .codePoints()
            .noneMatch(c -> Character.isISOControl(c) || (c >= 0xD800 && c <= 0xDFFF));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact ordinary PRESEEDED assignment required");
  }
}
