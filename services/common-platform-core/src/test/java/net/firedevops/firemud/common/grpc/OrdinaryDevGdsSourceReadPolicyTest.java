package net.firedevops.firemud.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.util.List;
import net.firedevops.firemud.common.authoring.DraftTerminalReadGrpcLimits;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.OriginalTenantCreationOutcomeReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.TenantCreationServiceGrpc;
import org.junit.jupiter.api.Test;

class OrdinaryDevGdsSourceReadPolicyTest {
  @Test
  void exactSourceReadMethodsExcludeMutationAndUnrelatedDescriptors() {
    var policy = GrpcRequestBytePolicy.ordinaryDevGdsSourceReads();
    var methods =
        List.of(
            method(AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod()),
            method(AuthoredWorldVersionStateServiceGrpc.getGetAuthoredWorldVersionStateMethod()),
            method(
                OriginalTenantCreationOutcomeReadServiceGrpc
                    .getResolveOriginalTenantCreationOutcomeMethod()),
            method(
                GameDesignDraftTerminalReadServiceGrpc
                    .getReadGameDesignDraftTerminalOutcomeMethod()));
    policy.requireExactlyRegistered(methods);
    assertThat(policy.transportMaximumBytes())
        .isEqualTo(DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES);
    assertThatThrownBy(() -> policy.requireExactlyRegistered(methods.subList(0, 3)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            policy.requireExactlyRegistered(
                List.of(
                    methods.get(0),
                    methods.get(1),
                    methods.get(2),
                    method(TenantCreationServiceGrpc.getCreateAuthorizedTenantMethod()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void tenantCreationClosedPolicyAllowsOnlyCreateAndOriginalClose() {
    var policy = GrpcRequestBytePolicy.ordinaryDevGdsTenantCreation();
    var methods =
        List.of(
            method(TenantCreationServiceGrpc.getCreateAuthorizedTenantMethod()),
            method(TenantCreationServiceGrpc.getCloseOriginalTenantCreationMethod()));
    policy.requireExactlyRegistered(methods);
    assertThat(policy.transportMaximumBytes()).isEqualTo(4096);
    assertThatThrownBy(() -> policy.requireExactlyRegistered(methods.subList(0, 1)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            policy.requireExactlyRegistered(
                List.of(
                    methods.get(0),
                    method(
                        OriginalTenantCreationOutcomeReadServiceGrpc
                            .getResolveOriginalTenantCreationOutcomeMethod()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void deliveryHasOnlyItsOwnExactDescriptorAndBound() {
    var policy = GrpcRequestBytePolicy.ordinaryDevGdsDraftSourceDelivery();
    var delivery =
        method(
            net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc
                .getDeliverInitialDraftSourceMethod());
    policy.requireExactlyRegistered(List.of(delivery));
    assertThat(policy.transportMaximumBytes())
        .isEqualTo(
            net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec
                .MAX_REQUEST_WIRE_BYTES);
    assertThatThrownBy(() ->
            policy.requireExactlyRegistered(
                List.of(
                    delivery,
                    method(
                        net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc
                            .getCreateInitialDraftMethod()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static <Q, R> ServerServiceDefinition method(MethodDescriptor<Q, R> descriptor) {
    return ServerServiceDefinition.builder(
            MethodDescriptor.extractFullServiceName(descriptor.getFullMethodName()))
        .addMethod(descriptor, ServerCalls.asyncUnaryCall((request, observer) -> {}))
        .build();
  }
}
