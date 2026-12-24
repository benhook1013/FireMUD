package net.firedevops.firemud.gamesession.service;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;

/**
 * Canonical terminal receipt of one ordinary first-walk launch: the instance that is RUNNING, the
 * committed first OPEN pointer and the owner evidence each of them rests on. It describes a
 * committed launch and authorizes nothing.
 */
public record OrdinaryFirstWalkLaunchResult(
    UUID operatorOperationId,
    String controlPlaneRequestId,
    String requestDigest,
    String originalTupleDigest,
    UUID gameInstanceId,
    UUID realmId,
    long pointerVersion,
    String worldActivationTerminalDigest,
    UUID worldAdmissionHoldId,
    String admissionTerminalProofDigest,
    UUID accountProtectionId,
    String accountSettlementDigest) {
  public static final int MAX_CANONICAL_BYTES = 4096;
  private static final String SCHEMA = "ordinary-first-walk-launch-result/v1";

  public OrdinaryFirstWalkLaunchResult {
    for (UUID id :
        new UUID[] {
          operatorOperationId, gameInstanceId, realmId, worldAdmissionHoldId, accountProtectionId
        }) {
      DraftAuthorizationFenceBinding.requireUuid(id);
    }
    if (!("first-walk-launch-" + operatorOperationId).equals(controlPlaneRequestId)
        || pointerVersion != 1L) {
      throw new IllegalArgumentException("Exact ordinary first OPEN launch result required");
    }
    for (String digest :
        new String[] {
          requestDigest,
          originalTupleDigest,
          worldActivationTerminalDigest,
          admissionTerminalProofDigest,
          accountSettlementDigest
        }) {
      if (digest == null || !digest.matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalArgumentException("Exact ordinary launch result digest required");
      }
    }
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    for (String value :
        new String[] {
          SCHEMA,
          OrdinaryFirstWalkLaunchRequest.NAMESPACE,
          operatorOperationId.toString(),
          controlPlaneRequestId,
          requestDigest,
          originalTupleDigest,
          gameInstanceId.toString(),
          realmId.toString(),
          Long.toString(pointerVersion),
          worldActivationTerminalDigest,
          worldAdmissionHoldId.toString(),
          admissionTerminalProofDigest,
          accountProtectionId.toString(),
          accountSettlementDigest
        }) {
      DraftAuthorizationFenceBinding.frame(out, value);
    }
    return out.toByteArray();
  }

  public String digest() {
    return DraftAuthorizationFenceBinding.digest(canonicalBytes());
  }

  public static OrdinaryFirstWalkLaunchResult decode(byte[] canonical) {
    if (canonical == null || canonical.length == 0 || canonical.length > MAX_CANONICAL_BYTES) {
      throw new IllegalArgumentException("Bounded ordinary launch result required");
    }
    var reader = new DraftAuthorizationFenceBinding.FrameReader(canonical);
    reader.expect(SCHEMA);
    reader.expect(OrdinaryFirstWalkLaunchRequest.NAMESPACE);
    var decoded =
        new OrdinaryFirstWalkLaunchResult(
            UUID.fromString(reader.text()),
            reader.text(),
            reader.text(),
            reader.text(),
            UUID.fromString(reader.text()),
            UUID.fromString(reader.text()),
            Long.parseLong(reader.text()),
            reader.text(),
            UUID.fromString(reader.text()),
            reader.text(),
            UUID.fromString(reader.text()),
            reader.text());
    reader.requireEnd();
    if (!Arrays.equals(canonical, decoded.canonicalBytes())) {
      throw new IllegalArgumentException("Canonical ordinary launch result required");
    }
    return decoded;
  }
}
