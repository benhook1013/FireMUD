package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.FrameReader;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcResponse;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftOutcomeRpcResponse;

/**
 * Strict bounded canonical owner wire codec. Authentication is the caller's transport obligation.
 */
public final class DevInitialDraftCreationGrpcCodec {
  public static final int MAX_REQUEST_BYTES = 8192;
  public static final int MAX_RECEIPT_BYTES = 16384;
  public static final int MAX_REQUEST_WIRE_BYTES = MAX_REQUEST_BYTES + 512;
  public static final int MAX_RESPONSE_WIRE_BYTES = MAX_RECEIPT_BYTES + 512;

  private DevInitialDraftCreationGrpcCodec() {}

  public record RpcRequest(UUID rpcRequestId, DevInitialDraftCreationRequest original) {
    public RpcRequest {
      DraftAuthorizationFenceBinding.requireUuid(rpcRequestId);
      Objects.requireNonNull(original);
    }
  }

  public static DevInitialDraftCreationRpcRequest request(
      UUID rpcRequestId, DevInitialDraftCreationRequest original) {
    var request = new RpcRequest(rpcRequestId, original);
    byte[] canonical = original.canonicalBytes();
    requireBound(canonical, MAX_REQUEST_BYTES);
    return DevInitialDraftCreationRpcRequest.newBuilder()
        .setSchemaVersion(1)
        .setRpcRequestId(request.rpcRequestId().toString())
        .setCanonicalRequest(ByteString.copyFrom(canonical))
        .build();
  }

  public static RpcRequest fromRequest(DevInitialDraftCreationRpcRequest message) {
    if (message == null
        || message.getSchemaVersion() != 1
        || !message.getUnknownFields().asMap().isEmpty()
        || message.getSerializedSize() > MAX_REQUEST_WIRE_BYTES) throw invalid();
    return new RpcRequest(
        uuid(message.getRpcRequestId()),
        decodeRequest(message.getCanonicalRequest().toByteArray()));
  }

  public static DevInitialDraftCreationRpcResponse response(
      RpcRequest request, DevInitialDraftCreationReceipt receipt) {
    if (!request.original().equals(receipt.request())) throw invalid();
    byte[] canonical = receipt.canonicalBytes();
    requireBound(canonical, MAX_RECEIPT_BYTES);
    return DevInitialDraftCreationRpcResponse.newBuilder()
        .setSchemaVersion(1)
        .setRpcRequestId(request.rpcRequestId().toString())
        .setCanonicalReceipt(ByteString.copyFrom(canonical))
        .build();
  }

  public static DevInitialDraftCreationReceipt verifyResponse(
      UUID rpcRequestId,
      DevInitialDraftCreationRequest original,
      DevInitialDraftCreationRpcResponse response) {
    DraftAuthorizationFenceBinding.requireUuid(rpcRequestId);
    if (response == null
        || response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSerializedSize() > MAX_RESPONSE_WIRE_BYTES
        || !rpcRequestId.toString().equals(response.getRpcRequestId())) throw invalid();
    var receipt = decodeReceipt(response.getCanonicalReceipt().toByteArray());
    if (!original.equals(receipt.request())) throw invalid();
    return receipt;
  }

  public static DevInitialDraftCreationRequest decodeRequest(byte[] canonical) {
    requireBound(canonical, MAX_REQUEST_BYTES);
    var reader = new FrameReader(canonical);
    String domain = reader.text();
    boolean successor = domain.equals(DevInitialDraftCreationRequest.SUCCESSOR_DOMAIN);
    if (!successor && !domain.equals(DevInitialDraftCreationRequest.CANONICAL_DOMAIN))
      throw invalid();
    var operatorId = uuid(reader.text());
    var targetId = uuid(reader.text());
    var binding =
        new Binding(
            reader.text(),
            uuid(reader.text()),
            uuid(reader.text()),
            uuid(reader.text()),
            reader.text(),
            reader.text());
    reader.expect("1");
    var tenant =
        new FreshTenantCreationEvidence(
            1,
            reader.text(),
            uuid(reader.text()),
            uuid(reader.text()),
            reader.text(),
            uuid(reader.text()),
            positive(reader.text()),
            reader.text(),
            reader.text(),
            reader.text());
    String digest = reader.text(), notes = reader.text();
    var request =
        new DevInitialDraftCreationRequest(
            operatorId,
            targetId,
            binding,
            tenant,
            digest,
            notes,
            uuid(reader.text()),
            reader.text(),
            reader.text(),
            reader.text(),
            successor ? uuid(reader.text()) : null);
    reader.requireEnd();
    if (!Arrays.equals(canonical, request.canonicalBytes())) throw invalid();
    return request;
  }

  public static DevInitialDraftCreationReceipt decodeReceipt(byte[] canonical) {
    requireBound(canonical, MAX_RECEIPT_BYTES);
    var reader = new FrameReader(canonical);
    reader.expect(DevInitialDraftCreationReceipt.CANONICAL_DOMAIN);
    var request = decodeRequest(reader.bytes());
    var target =
        new TargetProof(
            uuid(reader.text()),
            uuid(reader.text()),
            positive(reader.text()),
            reader.text(),
            positive(reader.text()),
            reader.text(),
            reader.text());
    UUID genesis = uuid(reader.text());
    String reviewed = reader.text(), grant = reader.text();
    reader.expect("1");
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            reader.text(),
            uuid(reader.text()),
            uuid(reader.text()),
            reader.text(),
            uuid(reader.text()),
            reader.text(),
            reader.text(),
            reader.text(),
            positive(reader.text()),
            reader.text(),
            reader.text(),
            reader.text());
    var receipt =
        new DevInitialDraftCreationReceipt(
            request, target, genesis, reviewed, grant, source, uuid(reader.text()));
    reader.requireEnd();
    if (!Arrays.equals(canonical, receipt.canonicalBytes())) throw invalid();
    return receipt;
  }

  public static DevInitialDraftOutcomeRpcResponse outcomeResponse(
      RpcRequest request, DevInitialDraftOutcome outcome) {
    if (!request.original().equals(outcome.request())) throw invalid();
    byte[] canonical = outcome.canonicalBytes();
    requireBound(canonical, MAX_RECEIPT_BYTES);
    var response =
        DevInitialDraftOutcomeRpcResponse.newBuilder()
            .setSchemaVersion(1)
            .setRpcRequestId(request.rpcRequestId().toString());
    switch (outcome) {
      case DevInitialDraftOutcome.Created ignored ->
          response.setCanonicalReceipt(ByteString.copyFrom(canonical));
      case DevInitialDraftOutcome.Refused ignored ->
          response.setCanonicalRefusal(ByteString.copyFrom(canonical));
    }
    return response.build();
  }

  public static DevInitialDraftOutcome verifyOutcome(
      UUID rpcRequestId,
      DevInitialDraftCreationRequest original,
      DevInitialDraftOutcomeRpcResponse response) {
    DraftAuthorizationFenceBinding.requireUuid(rpcRequestId);
    if (response == null
        || response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSerializedSize() > MAX_RESPONSE_WIRE_BYTES
        || !rpcRequestId.toString().equals(response.getRpcRequestId())
        || response.getCanonicalReceipt().isEmpty() == response.getCanonicalRefusal().isEmpty()) {
      throw invalid();
    }
    DevInitialDraftOutcome outcome =
        response.getCanonicalRefusal().isEmpty()
            ? new DevInitialDraftOutcome.Created(
                decodeReceipt(response.getCanonicalReceipt().toByteArray()))
            : decodeRefusal(response.getCanonicalRefusal().toByteArray());
    if (!original.equals(outcome.request())) throw invalid();
    return outcome;
  }

  public static DevInitialDraftOutcome.Refused decodeRefusal(byte[] canonical) {
    requireBound(canonical, MAX_RECEIPT_BYTES);
    var reader = new FrameReader(canonical);
    reader.expect(DevInitialDraftOutcome.Refused.CANONICAL_DOMAIN);
    var refusal =
        new DevInitialDraftOutcome.Refused(
            decodeRequest(reader.bytes()), reader.text(), positive(reader.text()));
    reader.requireEnd();
    if (!Arrays.equals(canonical, refusal.canonicalBytes())) throw invalid();
    return refusal;
  }

  private static UUID uuid(String value) {
    DraftAuthorizationFenceBinding.canonicalUuid(value);
    return UUID.fromString(value);
  }

  private static long positive(String value) {
    DraftAuthorizationFenceBinding.decimal(value, false);
    return Long.parseLong(value);
  }

  private static void requireBound(byte[] value, int maximum) {
    if (value == null || value.length == 0 || value.length > maximum) throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact bounded dev initial Draft owner wire required");
  }
}
