package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import net.firedevops.firemud.account.v1.DevOperatorCustodyRequest;
import net.firedevops.firemud.account.v1.DevOperatorCustodyResponse;

/** Strict map-free transport. No bearer or credentials are admitted. */
public final class DevOperatorCustodyGrpcCodec {
  public static final int MAX_WIRE_BYTES = 2048;

  private DevOperatorCustodyGrpcCodec() {}

  public static DevOperatorCustodyRequest request(
      UUID id, UUID target, String digest, DevOperatorAction action) {
    DevOperatorAction.requireId(id);
    DevOperatorAction.requireId(target);
    DevOperatorAction.requireDigest(digest);
    if (action != null
        && (!target.equals(action.targetOperationId()) || !digest.equals(action.requestDigest())))
      throw invalid();
    var builder =
        DevOperatorCustodyRequest.newBuilder()
            .setSchemaVersion(1)
            .setRpcRequestId(id.toString())
            .setTargetOperationId(target.toString())
            .setRequestDigest(digest);
    if (action != null) builder.setAction(ByteString.copyFrom(action.canonicalBytes()));
    return builder.build();
  }

  public static DevOperatorAction decodeAction(byte[] bytes) {
    if (bytes.length > MAX_WIRE_BYTES) throw invalid();
    String[] f = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
    if (f.length != 13
        || (!"firemud/dev-operator-action/v1".equals(f[0])
            && !"firemud/dev-operator-action/v2".equals(f[0]))
        || !DevOperatorAction.NAMESPACE.equals(f[1])
        || !f[12].isEmpty()) throw invalid();
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.valueOf(f[2]),
            uuid(f[3]),
            uuid(f[4]),
            uuid(f[5]),
            uuid(f[6]),
            uuid(f[7]),
            "-".equals(f[8]) ? null : uuid(f[8]),
            "-".equals(f[9]) ? null : uuid(f[9]),
            f[10],
            f[11],
            f[0].endsWith("/v2") ? 2 : 1);
    if (!Arrays.equals(bytes, action.canonicalBytes())) throw invalid();
    return action;
  }

  public static DevOperatorAction validateRequest(
      DevOperatorCustodyRequest request, DevOperatorAction.Kind kind, boolean readOnly) {
    if (request.getSchemaVersion() != 1
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getSerializedSize() > MAX_WIRE_BYTES) throw invalid();
    uuid(request.getRpcRequestId());
    UUID target = uuid(request.getTargetOperationId());
    DevOperatorAction.requireDigest(request.getRequestDigest());
    if (readOnly) {
      if (!request.getAction().isEmpty()) throw invalid();
      return null;
    }
    DevOperatorAction action = decodeAction(request.getAction().toByteArray());
    if (action.kind() != kind
        || !action.targetOperationId().equals(target)
        || !action.requestDigest().equals(request.getRequestDigest())) throw invalid();
    return action;
  }

  public static DevOperatorCustodyResponse response(
      DevOperatorCustodyRequest request, DevOperatorCustody custody) {
    var grant = custody.grant();
    return DevOperatorCustodyResponse.newBuilder()
        .setSchemaVersion(1)
        .setRpcRequestId(request.getRpcRequestId())
        .setAction(ByteString.copyFrom(grant.action().canonicalBytes()))
        .setTokenJti(grant.tokenJti().toString())
        .setAuthorityDigest(grant.authorityDigest())
        .setValidBeforeEpochMillis(grant.validBeforeEpochMillis())
        .setGrantDigest(grant.digest())
        .setOutcome(custody.outcome().name())
        .setReceiptDigest(custody.receiptDigest() == null ? "" : custody.receiptDigest())
        .build();
  }

  public static DevOperatorCustody verifyResponse(
      DevOperatorCustodyRequest request,
      DevOperatorAction.Kind kind,
      DevOperatorCustodyResponse response) {
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSerializedSize() > MAX_WIRE_BYTES
        || !request.getRpcRequestId().equals(response.getRpcRequestId())) throw invalid();
    var action = decodeAction(response.getAction().toByteArray());
    if (action.kind() != kind
        || !action.targetOperationId().toString().equals(request.getTargetOperationId())
        || !action.requestDigest().equals(request.getRequestDigest())
        || (!request.getAction().isEmpty() && !request.getAction().equals(response.getAction()))) {
      throw invalid();
    }
    var grant =
        new DevOperatorGrant(
            action,
            uuid(response.getTokenJti()),
            response.getAuthorityDigest(),
            response.getValidBeforeEpochMillis());
    if (!grant.digest().equals(response.getGrantDigest())) throw invalid();
    return new DevOperatorCustody(
        grant,
        DevOperatorCustody.Outcome.valueOf(response.getOutcome()),
        response.getReceiptDigest().isEmpty() ? null : response.getReceiptDigest());
  }

  private static UUID uuid(String value) {
    UUID id = UUID.fromString(value);
    DevOperatorAction.requireId(id);
    if (!id.toString().equals(value)) throw invalid();
    return id;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid exact developer operator custody transport");
  }
}
