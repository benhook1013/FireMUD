package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DevOperatorCustodyGrpcCodecTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  private static DevOperatorAction action() {
    return new DevOperatorAction(
        DevOperatorAction.Kind.CREATE_DRAFT,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        null,
        null,
        DIGEST,
        DIGEST);
  }

  @Test
  void exactActionAndGrantRoundTripAndCorrelatedResponse() {
    var action = action();
    var request =
        DevOperatorCustodyGrpcCodec.request(
            UUID.randomUUID(), action.targetOperationId(), action.requestDigest(), action);
    var grant = new DevOperatorGrant(action, UUID.randomUUID(), DIGEST, 1234);
    var custody = new DevOperatorCustody(grant, DevOperatorCustody.Outcome.HELD, null);
    assertThat(DevOperatorCustodyGrpcCodec.validateRequest(request, action.kind(), false))
        .isEqualTo(action);
    var response = DevOperatorCustodyGrpcCodec.response(request, custody);
    assertThat(DevOperatorCustodyGrpcCodec.verifyResponse(request, action.kind(), response))
        .isEqualTo(custody);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.verifyResponse(
                request,
                action.kind(),
                response.toBuilder().setRpcRequestId(UUID.randomUUID().toString()).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.verifyResponse(
                request,
                action.kind(),
                response.toBuilder().setGrantDigest("sha256:" + "b".repeat(64)).build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void acceptsLargestCanonicalActionAndEnforcesDecodeAndRequestByteCeilings() {
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            DIGEST,
            DIGEST);
    var request =
        DevOperatorCustodyGrpcCodec.request(
            UUID.randomUUID(), action.targetOperationId(), action.requestDigest(), action);
    int maximum = DevOperatorCustodyGrpcCodec.MAX_WIRE_BYTES;
    assertThat(DevOperatorCustodyGrpcCodec.validateRequest(request, action.kind(), false))
        .isEqualTo(action);

    // Each kind has one version: an assignment is v1 and nothing else.
    String exact = new String(action.canonicalBytes(), StandardCharsets.US_ASCII);
    assertThat(exact).startsWith("firemud/dev-operator-action/v1\n");
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.decodeAction(
                exact.replace("-action/v1", "-action/v2").getBytes(StandardCharsets.US_ASCII)))
        .isInstanceOf(IllegalArgumentException.class);

    // Canonical fields are fixed length: no valid action can reach 2048 bytes.
    // An invalid enum deliberately identifies the parsing branch at the size boundary.
    String invalid =
        new String(action.canonicalBytes(), StandardCharsets.US_ASCII)
            .replace("ASSIGN_PRESEEDED", "INVALID_KIND");
    byte[] atDecodeCap = paddedInvalidAction(invalid, maximum);
    assertThatThrownBy(() -> DevOperatorCustodyGrpcCodec.decodeAction(atDecodeCap))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No enum constant");
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.decodeAction(paddedInvalidAction(invalid, maximum + 1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid exact developer operator custody transport");

    // Both action lengths use the same two-byte protobuf length prefix.
    int actionLength = maximum - (request.getSerializedSize() - request.getAction().size());
    var atRequestCap =
        request.toBuilder()
            .setAction(ByteString.copyFrom(paddedInvalidAction(invalid, actionLength)))
            .build();
    var aboveRequestCap =
        request.toBuilder()
            .setAction(ByteString.copyFrom(paddedInvalidAction(invalid, actionLength + 1)))
            .build();
    assertThat(atRequestCap.getSerializedSize()).isEqualTo(maximum);
    assertThat(aboveRequestCap.getSerializedSize()).isEqualTo(maximum + 1);
    assertThatThrownBy(
            () -> DevOperatorCustodyGrpcCodec.validateRequest(atRequestCap, action.kind(), false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No enum constant");
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.validateRequest(aboveRequestCap, action.kind(), false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid exact developer operator custody transport");
  }

  private static byte[] paddedInvalidAction(String invalid, int length) {
    return (invalid.substring(0, invalid.length() - 1)
            + "x".repeat(length - invalid.length())
            + "\n")
        .getBytes(StandardCharsets.US_ASCII);
  }

  @Test
  void wrongTargetMethodAndWrongActionAndUnboundedFieldsRefused() {
    var action = action();
    var request =
        DevOperatorCustodyGrpcCodec.request(
            UUID.randomUUID(), action.targetOperationId(), action.requestDigest(), action);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.validateRequest(
                request, DevOperatorAction.Kind.ASSIGN_PRESEEDED, false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> DevOperatorCustodyGrpcCodec.validateRequest(request, action.kind(), true))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.validateRequest(
                request.toBuilder().setAction(ByteString.copyFrom(new byte[3000])).build(),
                action.kind(),
                false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.validateRequest(
                request.toBuilder().setTargetOperationId(UUID.randomUUID().toString()).build(),
                action.kind(),
                false))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
