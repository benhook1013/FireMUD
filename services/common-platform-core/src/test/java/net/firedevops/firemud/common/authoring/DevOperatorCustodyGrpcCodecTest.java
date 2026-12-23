package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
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
