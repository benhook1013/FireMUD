package net.firedevops.firemud.common.account.sourceintake;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeSettlementServiceGrpc;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;

/**
 * Game Design's file-backed mTLS client asking Account to settle one Entity or Automation intake
 * from that owner's own terminal. It carries no creator credential.
 */
public final class GrpcAccountSelectedOwnerIntakeSettlementClient
    extends AbstractReloadingBlockingGrpcClient<
        AccountSelectedOwnerIntakeSettlementServiceGrpc
            .AccountSelectedOwnerIntakeSettlementServiceBlockingStub> {
  // Covers Account's nested owner terminal read plus its own settlement.
  private static final long CALL_DEADLINE_SECONDS = 30L;

  private final String namespace;

  public GrpcAccountSelectedOwnerIntakeSettlementClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        endpoints,
        FileBackedMtls.require(tls, "Account selected-owner intake settlement"),
        channels,
        GrpcAccountSelectedOwnerIntakeSettlementClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Canonical workload namespace required");
    this.namespace = namespace;
  }

  public void init() throws SSLException, IOException {
    initOnce(
        "Account selected-owner intake settlement client is closed",
        "Account selected-owner intake settlement stub unavailable");
  }

  public SelectedOwnerIntakeSettlementEvidence.Result settle(
      SelectedOwnerIntakeSettlementEvidence.Request request) {
    requireNoAmbientSql("Account selected-owner intake settlement requires no ambient SQL");
    Objects.requireNonNull(request);
    if (!namespace.equals(request.targetNamespace()))
      throw new IllegalArgumentException("Account selected-owner settlement namespace mismatch");
    var response =
        withPublishedInitializedStub(
            "Account selected-owner intake settlement client unavailable",
            stub ->
                stub.withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .settleSelectedOwnerIntake(
                        SelectedOwnerIntakeSettlementGrpcCodec.toRequest(request)));
    try {
      return SelectedOwnerIntakeSettlementGrpcCodec.fromResponse(request, response);
    } catch (IllegalArgumentException malformed) {
      throw new IllegalStateException(
          "Account returned invalid selected-owner settlement evidence", malformed);
    }
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getAccountService();
  }

  @Override
  protected String defaultTarget() {
    return "account-service:6565";
  }

  @Override
  protected AccountSelectedOwnerIntakeSettlementServiceGrpc
          .AccountSelectedOwnerIntakeSettlementServiceBlockingStub
      buildStub(ManagedChannel channel) {
    String peer = "spiffe://firemud/ns/" + namespace + "/sa/account-service";
    return AccountSelectedOwnerIntakeSettlementServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer))
        .withMaxInboundMessageSize(SelectedOwnerIntakeSettlementGrpcCodec.MAX_RESPONSE_BYTES)
        .withCompression("gzip");
  }
}
