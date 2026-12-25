package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.UUID;

/**
 * The creator's grant expired without a launch, and Game Session will never launch this request.
 */
public record OrdinaryFirstWalkLaunchRefusal(
    UUID operatorOperationId,
    String requestDigest,
    String originalGrantDigest,
    long expiredGrantEpochMillis) {
  public static final int MAX_CANONICAL_BYTES = 512;
  private static final String SCHEMA = "ordinary-first-walk-launch-refusal/v1";

  public OrdinaryFirstWalkLaunchRefusal {
    DraftAuthorizationFenceBinding.requireUuid(operatorOperationId);
    DevOperatorAction.requireDigest(requestDigest);
    DevOperatorAction.requireDigest(originalGrantDigest);
    if (expiredGrantEpochMillis <= 0L) {
      throw new IllegalArgumentException("Exact expired first-walk launch grant required");
    }
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(out, SCHEMA);
    DraftAuthorizationFenceBinding.frame(out, operatorOperationId.toString());
    DraftAuthorizationFenceBinding.frame(out, requestDigest);
    DraftAuthorizationFenceBinding.frame(out, originalGrantDigest);
    DraftAuthorizationFenceBinding.frame(out, Long.toString(expiredGrantEpochMillis));
    return out.toByteArray();
  }

  /** Decodes only the exact canonical encoding; any other spelling of the same values refuses. */
  public static OrdinaryFirstWalkLaunchRefusal decode(byte[] canonical) {
    if (canonical == null || canonical.length == 0 || canonical.length > MAX_CANONICAL_BYTES) {
      throw new IllegalArgumentException("Bounded first-walk launch refusal required");
    }
    var reader = new DraftAuthorizationFenceBinding.FrameReader(canonical);
    reader.expect(SCHEMA);
    var decoded =
        new OrdinaryFirstWalkLaunchRefusal(
            UUID.fromString(reader.text()),
            reader.text(),
            reader.text(),
            Long.parseLong(reader.text()));
    reader.requireEnd();
    if (!Arrays.equals(canonical, decoded.canonicalBytes())) {
      throw new IllegalArgumentException("Canonical first-walk launch refusal required");
    }
    return decoded;
  }
}
