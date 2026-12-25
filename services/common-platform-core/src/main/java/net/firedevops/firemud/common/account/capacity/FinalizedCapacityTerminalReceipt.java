package net.firedevops.firemud.common.account.capacity;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import tools.jackson.databind.json.JsonMapper;

/**
 * Immutable Game Session terminal evidence for one admitted original NEW binding. It names the
 * original admission, its FINAL session, the Account lease lineage and the exact reservation.
 * Content alone is never authority: Account accepts it only from the authenticated owner.
 */
public record FinalizedCapacityTerminalReceipt(
    UUID receiptId,
    OriginalNewCapacityExecution execution,
    BigInteger bindingGeneration,
    String finalSessionSha256,
    UUID leaseId,
    BigInteger leaseFence,
    String leaseEvidenceSha256) {
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  public FinalizedCapacityTerminalReceipt {
    TenantCapacityAdmission.uuid(receiptId);
    TenantCapacityAdmission.uuid(leaseId);
    Objects.requireNonNull(execution);
    if (Objects.requireNonNull(bindingGeneration).signum() <= 0
        || Objects.requireNonNull(leaseFence).signum() <= 0
        || finalSessionSha256 == null
        || !finalSessionSha256.matches("[0-9a-f]{64}")
        || leaseEvidenceSha256 == null
        || !leaseEvidenceSha256.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Exact terminal capacity receipt required");
  }

  /** The covered units are always the complete finalized reservation. */
  public long retiredUnits() {
    return Objects.requireNonNull(execution.request().capacityDelta());
  }

  public byte[] canonicalBytes() {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("schema", "gs-finalized-capacity-terminal/v1");
    fields.put("receiptId", receiptId.toString());
    fields.put("executionDigest", execution.digest());
    fields.put("transitionId", execution.transitionId().toString());
    fields.put("bindingGeneration", bindingGeneration.toString());
    fields.put("finalSessionSha256", finalSessionSha256);
    fields.put("leaseId", leaseId.toString());
    fields.put("leaseFence", leaseFence.toString());
    fields.put("leaseEvidenceSha256", leaseEvidenceSha256);
    fields.put("reservationId", execution.reservation().reservationId().toString());
    fields.put("reservationFence", Long.toString(execution.reservation().reservationFence()));
    fields.put("retiredUnits", Long.toString(retiredUnits()));
    fields.put(
        "canonicalExecution", Base64.getEncoder().encodeToString(execution.canonicalBytes()));
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(MAPPER.writeValueAsString(fields));
    } catch (java.io.IOException malformed) {
      throw new IllegalArgumentException("Invalid terminal capacity receipt", malformed);
    }
  }

  public String digest() {
    return "sha256:" + OriginalNewCapacityExecution.sha256(canonicalBytes());
  }

  /** Whether retained FINAL readback bytes name this exact execution. */
  public boolean isNamedBy(byte[] ownerReadback) {
    return contains(ownerReadback, execution.digest().getBytes(StandardCharsets.US_ASCII))
        || contains(ownerReadback, execution.canonicalBytes());
  }

  private static boolean contains(byte[] content, byte[] value) {
    if (content == null) return false;
    // ISO-8859-1 maps every byte to one character, so this is an exact byte search.
    return new String(content, StandardCharsets.ISO_8859_1)
        .contains(new String(value, StandardCharsets.ISO_8859_1));
  }

  @Override
  public String toString() {
    return "FinalizedCapacityTerminalReceipt[redacted]";
  }
}
