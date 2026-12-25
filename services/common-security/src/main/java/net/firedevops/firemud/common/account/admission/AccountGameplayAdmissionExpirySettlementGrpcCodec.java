package net.firedevops.firemud.common.account.admission;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.account.v1.SettleExpiredGameplayAdmissionLeaseRequest;
import net.firedevops.firemud.account.v1.SettleExpiredGameplayAdmissionLeaseResponse;

/** Closed transport shape for settling one expired original NEW attempt. It grants nothing. */
public final class AccountGameplayAdmissionExpirySettlementGrpcCodec {
  public static final int MAX_WIRE_BYTES = 128 * 1024;

  private AccountGameplayAdmissionExpirySettlementGrpcCodec() {}

  /** The exact original lease and transition, named by Game Session's retained settlement. */
  public record Settlement(
      AccountGameplayAdmissionLeaseEvidence lease, UUID transitionId, UUID settlementId) {
    public Settlement {
      Objects.requireNonNull(lease);
      uuid(Objects.requireNonNull(transitionId).toString());
      uuid(Objects.requireNonNull(settlementId).toString());
      if (lease.leaseKind() != AccountGameplayAdmissionLeaseEvidence.LeaseKind.NEW_BINDING
          || lease.carrier().containsKey("expectedOldBindingGeneration")
          || lease.carrier().containsKey("resumeEpisodeId")) throw invalid();
    }

    @Override
    public String toString() {
      return "ExpiredAdmissionSettlement[redacted]";
    }
  }

  public static SettleExpiredGameplayAdmissionLeaseRequest toRequest(Settlement settlement) {
    var wire =
        SettleExpiredGameplayAdmissionLeaseRequest.newBuilder()
            .addSchemaVersion(1)
            .addOriginalLeaseEvidenceUtf8(
                ByteString.copyFrom(settlement.lease().canonicalJson(), StandardCharsets.UTF_8))
            .addTransitionUuid(settlement.transitionId().toString())
            .addSettlementUuid(settlement.settlementId().toString())
            .build();
    parseRequest(wire);
    return wire;
  }

  public static Settlement parseRequest(SettleExpiredGameplayAdmissionLeaseRequest wire) {
    closed(wire);
    if (one(wire.getSchemaVersionList()) != 1) throw invalid();
    ByteString bytes = one(wire.getOriginalLeaseEvidenceUtf8List());
    if (bytes.size() > AccountGameplayAdmissionLeaseEvidence.MAX_EVIDENCE_BYTES
        || !bytes.isValidUtf8()) throw invalid();
    var lease = AccountGameplayAdmissionLeaseEvidence.parseCanonical(bytes.toStringUtf8());
    if (!bytes.equals(ByteString.copyFrom(lease.canonicalJson(), StandardCharsets.UTF_8)))
      throw invalid();
    return new Settlement(
        lease, uuid(one(wire.getTransitionUuidList())), uuid(one(wire.getSettlementUuidList())));
  }

  public static SettleExpiredGameplayAdmissionLeaseResponse toResponse(Settlement settlement) {
    return SettleExpiredGameplayAdmissionLeaseResponse.newBuilder()
        .addSchemaVersion(1)
        .addOriginalLeaseSha256(settlement.lease().sha256())
        .addTransitionUuid(settlement.transitionId().toString())
        .addSettlementUuid(settlement.settlementId().toString())
        .build();
  }

  /** Accepts only the durable settlement of exactly what was asked. */
  public static void requireResponse(
      Settlement expected, SettleExpiredGameplayAdmissionLeaseResponse wire) {
    closed(wire);
    if (!toResponse(expected).equals(wire)) throw invalid();
  }

  private static void closed(Message wire) {
    if (wire == null
        || wire.getSerializedSize() > MAX_WIRE_BYTES
        || !wire.getUnknownFields().asMap().isEmpty()) throw invalid();
  }

  private static <T> T one(List<T> values) {
    if (values.size() != 1) throw invalid();
    return values.getFirst();
  }

  private static UUID uuid(String value) {
    UUID id = UUID.fromString(value);
    if (!id.toString().equals(value) || id.version() != 4 || id.variant() != 2) throw invalid();
    return id;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Malformed expired admission settlement");
  }
}
