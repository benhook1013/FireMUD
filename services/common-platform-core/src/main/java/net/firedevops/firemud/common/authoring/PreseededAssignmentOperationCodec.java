package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.account.v1.ReadPreseededOperationRequest;
import net.firedevops.firemud.account.v1.ReadPreseededOperationResponse;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;

/** Closed existing assignment operation. No bearer, token JTI or authority snapshot is returned. */
public final class PreseededAssignmentOperationCodec {
  public static final int MAX_REQUEST_BYTES = 128;
  public static final int MAX_RESPONSE_BYTES =
      2 * OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES + 4096;

  private PreseededAssignmentOperationCodec() {}

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Result(
      DevOperatorAction action,
      AssignPreseededActorRequest request,
      String grantDigest,
      long validBeforeEpochMillis,
      DevOperatorCustody.Outcome outcome,
      OrdinaryDevPreseededActorAssignmentReceipt receipt,
      String receiptDigest) {
    public Result {
      Objects.requireNonNull(action);
      Objects.requireNonNull(request);
      if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED
          || !digest(grantDigest)
          || validBeforeEpochMillis <= 0
          || outcome == null) throw invalid();
      var canonical = OrdinaryDevPreseededAssignmentWire.canonicalIntent(request);
      OrdinaryDevPreseededAssignmentWire.requireAction(action, canonical, request);
      if (outcome == DevOperatorCustody.Outcome.HELD) {
        if (receipt != null || receiptDigest != null) throw invalid();
      } else if (outcome == DevOperatorCustody.Outcome.COMMITTED) {
        if (!digest(receiptDigest)
            || !receiptDigest.equals(
                DevOperatorAction.sha256(
                    OrdinaryDevPreseededAssignmentWire.committedReceipt(
                        action, grantDigest, canonical, request, receipt)))) {
          throw invalid();
        }
      } else throw invalid();
    }

    public UUID operationId() {
      return action.operatorOperationId();
    }
  }

  public static ReadPreseededOperationRequest request(UUID operation) {
    requireUuid(operation);
    return ReadPreseededOperationRequest.newBuilder()
        .addSchemaVersion(1)
        .addOperatorOperationId(operation.toString())
        .build();
  }

  public static UUID fromRequest(ReadPreseededOperationRequest wire) {
    if (wire == null
        || wire.getSerializedSize() > MAX_REQUEST_BYTES
        || !wire.getUnknownFields().asMap().isEmpty()
        || wire.getSchemaVersionCount() != 1
        || wire.getSchemaVersion(0) != 1
        || wire.getOperatorOperationIdCount() != 1) throw invalid();
    UUID operation = UUID.fromString(wire.getOperatorOperationId(0));
    requireUuid(operation);
    if (!request(operation).equals(wire)) throw invalid();
    return operation;
  }

  public static Result fromStored(
      DevOperatorAction action,
      byte[] requestBytes,
      String grantDigest,
      long expires,
      DevOperatorCustody.Outcome outcome,
      byte[] receiptBytes,
      String receiptDigest) {
    if (requestBytes == null
        || requestBytes.length > OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES
        || receiptBytes != null
            && receiptBytes.length > OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES) {
      throw invalid();
    }
    try {
      var request = AssignPreseededActorRequest.parseFrom(requestBytes);
      if (!Arrays.equals(request.toByteArray(), requestBytes)) throw invalid();
      var receipt =
          receiptBytes == null
              ? null
              : OrdinaryDevPreseededActorAssignmentReceipt.parseFrom(receiptBytes);
      if (receipt != null && !Arrays.equals(receipt.toByteArray(), receiptBytes)) throw invalid();
      return new Result(action, request, grantDigest, expires, outcome, receipt, receiptDigest);
    } catch (InvalidProtocolBufferException malformed) {
      throw invalid();
    }
  }

  public static ReadPreseededOperationResponse toResponse(Result result) {
    var response =
        ReadPreseededOperationResponse.newBuilder()
            .setSchemaVersion(1)
            .setOperatorOperationId(result.operationId().toString())
            .setOriginalAction(ByteString.copyFrom(result.action().canonicalBytes()))
            .setOriginalOwnerRequest(result.request().toByteString())
            .setOriginalGrantDigest(result.grantDigest())
            .setOriginalValidBeforeEpochMillis(result.validBeforeEpochMillis())
            .setOutcome(result.outcome().name());
    if (result.receipt() != null) {
      response
          .setCommittedReceipt(result.receipt().toByteString())
          .setCommittedReceiptDigest(result.receiptDigest());
    }
    var built = response.build();
    if (built.getSerializedSize() > MAX_RESPONSE_BYTES) throw invalid();
    return built;
  }

  public static Result fromResponse(UUID operation, ReadPreseededOperationResponse response) {
    requireUuid(operation);
    if (response == null
        || response.getSerializedSize() > MAX_RESPONSE_BYTES
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSchemaVersion() != 1
        || !operation.toString().equals(response.getOperatorOperationId())) throw invalid();
    var action =
        DevOperatorCustodyGrpcCodec.decodeAction(response.getOriginalAction().toByteArray());
    if (!operation.equals(action.operatorOperationId())) throw invalid();
    var result =
        fromStored(
            action,
            response.getOriginalOwnerRequest().toByteArray(),
            response.getOriginalGrantDigest(),
            response.getOriginalValidBeforeEpochMillis(),
            DevOperatorCustody.Outcome.valueOf(response.getOutcome()),
            response.getCommittedReceipt().isEmpty()
                ? null
                : response.getCommittedReceipt().toByteArray(),
            response.getCommittedReceiptDigest().isEmpty()
                ? null
                : response.getCommittedReceiptDigest());
    if (!toResponse(result).equals(response)) throw invalid();
    return result;
  }

  private static boolean digest(String value) {
    return value != null && value.matches("sha256:[0-9a-f]{64}");
  }

  private static void requireUuid(UUID value) {
    if (value == null || value.equals(new UUID(0, 0))) throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException(
        "Exact retained PRESEEDED assignment operation unavailable");
  }
}
