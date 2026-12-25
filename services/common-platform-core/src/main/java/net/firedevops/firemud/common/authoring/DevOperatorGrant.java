package net.firedevops.firemud.common.authoring;

import java.util.Objects;
import java.util.UUID;

/** Exact finite Account hold metadata, useful only after authenticated current owner readback. */
public record DevOperatorGrant(
    DevOperatorAction action, UUID tokenJti, String authorityDigest, long validBeforeEpochMillis) {
  public DevOperatorGrant {
    Objects.requireNonNull(action);
    DevOperatorAction.requireId(tokenJti);
    DevOperatorAction.requireDigest(authorityDigest);
    if (validBeforeEpochMillis <= 0 || validBeforeEpochMillis > 9_007_199_254_740_991L) {
      throw new IllegalArgumentException("Exact bounded developer operator grant required");
    }
  }

  public byte[] canonicalBytes() {
    return DevOperatorAction.frame(
        "firemud/dev-operator-grant/v" + action.kind().schemaVersion(),
        action.digest(),
        tokenJti.toString(),
        authorityDigest,
        Long.toString(validBeforeEpochMillis));
  }

  public String digest() {
    return DevOperatorAction.sha256(canonicalBytes());
  }
}
