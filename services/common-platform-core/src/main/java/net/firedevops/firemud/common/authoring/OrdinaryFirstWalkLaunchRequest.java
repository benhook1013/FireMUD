package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;

/**
 * Immutable selectors for one ordinary dev launch of an already published authored world.
 *
 * <p>These are identifiers and expected digests only, never permission or proof: the launch owner
 * reads every fact back from the service that owns it and refuses any difference.
 */
public record OrdinaryFirstWalkLaunchRequest(
    UUID operatorOperationId,
    UUID canonicalTenantId,
    UUID creatorAccountId,
    UUID canonicalVersionId,
    long gameTemplateId,
    UUID sourceOperationId,
    UUID worldIntakeRequestId,
    UUID tenantCreationRequestId,
    String tenantCreationRequestDigest,
    String worldSlug,
    String realmSlug,
    String publishWorkflowId,
    String publishedReleaseDigest) {
  public static final String NAMESPACE = "playable-dev";
  public static final int MAX_CANONICAL_BYTES = 4096;
  private static final String SCHEMA = "ordinary-first-walk-launch-request/v1";
  private static final String CONTROL_PLANE_PREFIX = "first-walk-launch-";
  private static final int MAX_WORKFLOW_ID_LENGTH = 256;

  public OrdinaryFirstWalkLaunchRequest {
    for (UUID id :
        new UUID[] {
          operatorOperationId,
          canonicalTenantId,
          creatorAccountId,
          canonicalVersionId,
          sourceOperationId,
          worldIntakeRequestId,
          tenantCreationRequestId
        }) {
      DraftAuthorizationFenceBinding.requireUuid(id);
    }
    if (gameTemplateId <= 0L
        || operatorOperationId.equals(sourceOperationId)
        || operatorOperationId.equals(worldIntakeRequestId)
        || operatorOperationId.equals(tenantCreationRequestId)
        || !RealmEntryPolicy.isCanonicalSlug(worldSlug)
        || !RealmEntryPolicy.isCanonicalSlug(realmSlug)
        || publishWorkflowId == null
        || publishWorkflowId.length() > MAX_WORKFLOW_ID_LENGTH
        || !publishWorkflowId.matches("[\\x21-\\x7e]+")) {
      throw new IllegalArgumentException("Exact ordinary first-walk launch selectors required");
    }
    DevOperatorAction.requireDigest(tenantCreationRequestDigest);
    DevOperatorAction.requireDigest(publishedReleaseDigest);
  }

  /** The one Game Session control-plane request that this operator operation can ever own. */
  public String controlPlaneRequestId() {
    return controlPlaneRequestId(operatorOperationId);
  }

  public static String controlPlaneRequestId(UUID operatorOperationId) {
    return CONTROL_PLANE_PREFIX + operatorOperationId;
  }

  /**
   * The creator's operator action for exactly this request on the tenant that the given completed
   * creation produced. Its target operation is derived, so one operator operation owns one launch.
   */
  public DevOperatorAction operatorAction(
      UUID tenantCreationOperationId, String tenantCreationReceiptDigest) {
    return new DevOperatorAction(
        DevOperatorAction.Kind.LAUNCH_FIRST_WALK,
        operatorOperationId,
        UUID.nameUUIDFromBytes(controlPlaneRequestId().getBytes(StandardCharsets.US_ASCII)),
        tenantCreationOperationId,
        canonicalTenantId,
        creatorAccountId,
        null,
        canonicalVersionId,
        tenantCreationReceiptDigest,
        digest());
  }

  /** The exact StartSession action that an authorization for this launch must carry. */
  public StartSessionOperatorAction startSessionAction() {
    return new StartSessionOperatorAction(
        StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
        StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
        new StartSessionOperatorAction.Scope(canonicalTenantId, NAMESPACE),
        new StartSessionOperatorAction.Target(gameTemplateId, creatorAccountId),
        StartSessionOperatorAction.ExpectedVersion.ABSENT,
        new StartSessionOperatorAction.Mutation(StartSessionOperatorAction.ClientIp.absent()),
        "Ordinary first-walk launch " + digest());
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    for (String value :
        new String[] {
          SCHEMA,
          NAMESPACE,
          operatorOperationId.toString(),
          canonicalTenantId.toString(),
          creatorAccountId.toString(),
          canonicalVersionId.toString(),
          Long.toString(gameTemplateId),
          sourceOperationId.toString(),
          worldIntakeRequestId.toString(),
          tenantCreationRequestId.toString(),
          tenantCreationRequestDigest,
          worldSlug,
          realmSlug,
          publishWorkflowId,
          publishedReleaseDigest
        }) {
      DraftAuthorizationFenceBinding.frame(out, value);
    }
    return out.toByteArray();
  }

  public String digest() {
    return DraftAuthorizationFenceBinding.digest(canonicalBytes());
  }

  /** Decodes only the exact canonical encoding; any other spelling of the same values refuses. */
  public static OrdinaryFirstWalkLaunchRequest decode(byte[] canonical) {
    if (canonical == null || canonical.length == 0 || canonical.length > MAX_CANONICAL_BYTES) {
      throw new IllegalArgumentException("Bounded ordinary first-walk launch request required");
    }
    var reader = new DraftAuthorizationFenceBinding.FrameReader(canonical);
    reader.expect(SCHEMA);
    reader.expect(NAMESPACE);
    var decoded =
        new OrdinaryFirstWalkLaunchRequest(
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            Long.parseLong(reader.text()),
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            reader.text(),
            reader.text(),
            reader.text(),
            reader.text(),
            reader.text());
    reader.requireEnd();
    if (!Arrays.equals(canonical, decoded.canonicalBytes())) {
      throw new IllegalArgumentException("Canonical ordinary first-walk launch request required");
    }
    return decoded;
  }
}
