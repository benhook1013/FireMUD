package net.firedevops.firemud.common.account.capacity;

import com.google.protobuf.Message;
import java.math.BigInteger;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.account.v1.RetireFinalizedTenantCapacityRequest;
import net.firedevops.firemud.account.v1.RetireFinalizedTenantCapacityResponse;

/** Strict bounded content mapping of the terminal receipt. TLS identity is never an input. */
public final class FinalizedCapacityRetirementGrpcCodec {
  private FinalizedCapacityRetirementGrpcCodec() {}

  public static RetireFinalizedTenantCapacityRequest toRequest(
      FinalizedCapacityTerminalReceipt receipt) {
    var execution = receipt.execution();
    var wire =
        RetireFinalizedTenantCapacityRequest.newBuilder()
            .addAttempt(TenantCapacityAdmissionGrpcCodec.toRequest(execution.request()))
            .addReservation(
                TenantCapacityAdmissionGrpcCodec.toResponse(
                    execution.request(), execution.reservation()))
            .addReceiptId(receipt.receiptId().toString())
            .addTransitionId(execution.transitionId().toString())
            .addCandidateDigest(execution.candidateDigest())
            .addSelectedOwnerId(execution.selectedOwnerId())
            .addSelectedOwnerFence(execution.selectedOwnerFence())
            .addBindingGeneration(receipt.bindingGeneration().toString())
            .addFinalSessionSha256(receipt.finalSessionSha256())
            .addLeaseId(receipt.leaseId().toString())
            .addLeaseFence(receipt.leaseFence().toString())
            .addLeaseEvidenceSha256(receipt.leaseEvidenceSha256())
            .build();
    clean(wire, TenantCapacityAdmissionGrpcCodec.MAX_REQUEST_WIRE_BYTES);
    return wire;
  }

  public static FinalizedCapacityTerminalReceipt parseRequest(
      RetireFinalizedTenantCapacityRequest wire) {
    try {
      clean(wire, TenantCapacityAdmissionGrpcCodec.MAX_REQUEST_WIRE_BYTES);
      var request = TenantCapacityAdmissionGrpcCodec.parseRequest(one(wire.getAttemptList()));
      return new FinalizedCapacityTerminalReceipt(
          uuid(one(wire.getReceiptIdList())),
          new OriginalNewCapacityExecution(
              request,
              TenantCapacityAdmissionGrpcCodec.requireResponse(
                  request, one(wire.getReservationList())),
              uuid(one(wire.getTransitionIdList())),
              one(wire.getCandidateDigestList()),
              one(wire.getSelectedOwnerIdList()),
              one(wire.getSelectedOwnerFenceList())),
          decimal(one(wire.getBindingGenerationList())),
          one(wire.getFinalSessionSha256List()),
          uuid(one(wire.getLeaseIdList())),
          decimal(one(wire.getLeaseFenceList())),
          one(wire.getLeaseEvidenceSha256List()));
    } catch (RuntimeException malformed) {
      throw invalid();
    }
  }

  public static RetireFinalizedTenantCapacityResponse toResponse(
      FinalizedCapacityTerminalReceipt receipt) {
    return RetireFinalizedTenantCapacityResponse.newBuilder()
        .addReceiptId(receipt.receiptId().toString())
        .addReceiptDigest(receipt.digest())
        .addReservationId(receipt.execution().reservation().reservationId().toString())
        .addRetiredUnits(receipt.retiredUnits())
        .build();
  }

  /** Only Account's exact acknowledgement of this receipt settles delivery. */
  public static void requireResponse(
      FinalizedCapacityTerminalReceipt receipt, RetireFinalizedTenantCapacityResponse wire) {
    if (!toResponse(receipt).equals(wire)) throw invalid();
  }

  private static <T> T one(List<T> values) {
    if (values.size() != 1) throw invalid();
    return values.getFirst();
  }

  private static UUID uuid(String text) {
    UUID id = UUID.fromString(text);
    if (!id.toString().equals(text)) throw invalid();
    return id;
  }

  private static BigInteger decimal(String text) {
    if (!text.matches("[1-9][0-9]{0,77}")) throw invalid();
    return new BigInteger(text);
  }

  private static void clean(Message wire, int maximum) {
    if (wire == null
        || wire.getSerializedSize() <= 0
        || wire.getSerializedSize() > maximum
        || !wire.getUnknownFields().asMap().isEmpty()) throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid finalized capacity retirement");
  }
}
