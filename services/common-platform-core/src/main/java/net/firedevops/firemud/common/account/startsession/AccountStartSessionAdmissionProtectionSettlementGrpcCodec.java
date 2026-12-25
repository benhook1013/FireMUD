package net.firedevops.firemud.common.account.startsession;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionRequest;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionResponse;

/** Closed, bounded protobuf mapping for Account's exact admission-protection settlement. */
public final class AccountStartSessionAdmissionProtectionSettlementGrpcCodec {
  /** Small selector only; no caller-supplied terminal bytes are accepted. */
  public static final int MAX_REQUEST_WIRE_BYTES = 512;

  /** Existing complete settlement cap plus bounded protobuf framing and correlation. */
  public static final int MAX_RESPONSE_WIRE_BYTES =
      AccountStartSessionAdmissionProtectionSettlementEvidence.MAX_CANONICAL_BYTES + 256;

  private static final int SCHEMA_VERSION = 1;
  private static final Pattern POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]{0,18}");

  private AccountStartSessionAdmissionProtectionSettlementGrpcCodec() {}

  public static SettleOriginalStartSessionAdmissionProtectionRequest toRequest(
      AccountStartSessionAdmissionProtectionSettlementInput input) {
    Objects.requireNonNull(input, "Admission protection settlement input required");
    var request =
        SettleOriginalStartSessionAdmissionProtectionRequest.newBuilder()
            .addSchemaVersion(SCHEMA_VERSION)
            .addTargetNamespace(input.targetNamespace())
            .addSettlementRequestId(input.settlementRequestId().toString())
            .addAccountProtectionId(input.accountProtectionId().toString())
            .addAccountProtectionFence(Long.toString(input.accountProtectionFence()))
            .build();
    requireBudget(request, MAX_REQUEST_WIRE_BYTES);
    return request;
  }

  /** Must be called only after exact same-namespace Game Session peer authentication. */
  public static AccountStartSessionAdmissionProtectionSettlementInput fromRequest(
      SettleOriginalStartSessionAdmissionProtectionRequest request, String expectedNamespace) {
    Objects.requireNonNull(request, "Admission protection settlement request required");
    requireBudget(request, MAX_REQUEST_WIRE_BYTES);
    if (request.getSchemaVersionCount() != 1
        || request.getTargetNamespaceCount() != 1
        || request.getSettlementRequestIdCount() != 1
        || request.getAccountProtectionIdCount() != 1
        || request.getAccountProtectionFenceCount() != 1
        || request.getSchemaVersion(0) != SCHEMA_VERSION
        || !request.getTargetNamespace(0).equals(expectedNamespace)
        || !POSITIVE_DECIMAL.matcher(request.getAccountProtectionFence(0)).matches()) {
      throw invalid("Unsupported schema, duplicate field, fence, or target namespace");
    }
    var input =
        new AccountStartSessionAdmissionProtectionSettlementInput(
            expectedNamespace,
            UUID.fromString(request.getSettlementRequestId(0)),
            UUID.fromString(request.getAccountProtectionId(0)),
            Long.parseLong(request.getAccountProtectionFence(0)));
    // Re-encoding rejects unknown fields and noncanonical UUID text in one comparison.
    if (!toRequest(input).equals(request)) {
      throw invalid("Admission protection settlement request is not its exact closed encoding");
    }
    return input;
  }

  public static SettleOriginalStartSessionAdmissionProtectionResponse toResponse(
      AccountStartSessionAdmissionProtectionSettlementInput input,
      AccountStartSessionAdmissionProtectionSettlementEvidence evidence) {
    requireMatches(input, evidence);
    var response =
        SettleOriginalStartSessionAdmissionProtectionResponse.newBuilder()
            .addSchemaVersion(SCHEMA_VERSION)
            .addSettlementRequestId(input.settlementRequestId().toString())
            .addSettlementEvidenceCanonicalBytes(ByteString.copyFrom(evidence.canonicalBytes()))
            .build();
    requireBudget(response, MAX_RESPONSE_WIRE_BYTES);
    return response;
  }

  public static AccountStartSessionAdmissionProtectionSettlementEvidence fromResponse(
      AccountStartSessionAdmissionProtectionSettlementInput input,
      SettleOriginalStartSessionAdmissionProtectionResponse response) {
    Objects.requireNonNull(response, "Admission protection settlement response required");
    requireBudget(response, MAX_RESPONSE_WIRE_BYTES);
    if (response.getSettlementEvidenceCanonicalBytesCount() != 1) {
      throw invalid("Complete Account settlement evidence is required exactly once");
    }
    var evidence =
        AccountStartSessionAdmissionProtectionSettlementEvidence.decode(
            response.getSettlementEvidenceCanonicalBytes(0).toByteArray());
    if (!toResponse(input, evidence).equals(response)) {
      throw invalid("Admission protection settlement response is not its exact closed encoding");
    }
    return evidence;
  }

  private static void requireMatches(
      AccountStartSessionAdmissionProtectionSettlementInput input,
      AccountStartSessionAdmissionProtectionSettlementEvidence evidence) {
    Objects.requireNonNull(input, "Admission protection settlement input required");
    Objects.requireNonNull(evidence, "Durable Account settlement evidence required");
    var protection = evidence.protection();
    if (!input.accountProtectionId().equals(protection.accountProtectionId())
        || input.accountProtectionFence() != protection.accountProtectionFence()
        || !input
            .targetNamespace()
            .equals(evidence.terminal().holdIdentity().request().targetNamespace())) {
      throw invalid("Durable settlement differs from the exact request identity");
    }
  }

  private static void requireBudget(Message message, int maximum) {
    if (message.getSerializedSize() <= 0 || message.getSerializedSize() > maximum) {
      throw invalid("Admission protection settlement message exceeds its wire budget");
    }
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException(reason);
  }
}
