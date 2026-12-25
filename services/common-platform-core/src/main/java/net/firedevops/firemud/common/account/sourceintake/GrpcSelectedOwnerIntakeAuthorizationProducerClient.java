package net.firedevops.firemud.common.account.sourceintake;

import io.grpc.CompositeCallCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;

/** Game Design's file-backed mTLS client for one Entity or Automation intake authorization. */
public final class GrpcSelectedOwnerIntakeAuthorizationProducerClient
    extends AbstractReloadingBlockingGrpcClient<
        AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc
            .AccountSelectedOwnerIntakeAuthorizationProducerServiceBlockingStub> {
  // Covers Account's nested Game Design source read plus its authorization and persistence.
  private static final long CALL_DEADLINE_SECONDS = 30L;

  private final String namespace;

  public GrpcSelectedOwnerIntakeAuthorizationProducerClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        endpoints,
        FileBackedMtls.require(tls, "Account selected-owner intake authorization"),
        channels,
        GrpcSelectedOwnerIntakeAuthorizationProducerClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Canonical workload namespace required");
    this.namespace = namespace;
  }

  public void init() throws SSLException, IOException {
    initOnce(
        "Account selected-owner intake authorization client is closed",
        "Account selected-owner intake authorization stub unavailable");
  }

  public SelectedOwnerIntakeAuthorizationProducerEvidence.Result authorize(
      SelectedOwnerIntakeAuthorizationProducerEvidence.Request request,
      String originalCreatorCredential) {
    requireNoAmbientSql("Account selected-owner intake authorization requires no ambient SQL");
    Objects.requireNonNull(request);
    if (!namespace.equals(request.targetNamespace()))
      throw new IllegalArgumentException("Account selected-owner intake namespace mismatch");
    try {
      var response =
          withPublishedInitializedStub(
              "Account selected-owner intake authorization client unavailable",
              stub ->
                  stub.withCallCredentials(
                          new CompositeCallCredentials(
                              new GrpcServerPeerIdentityCallCredentials(peer()),
                              SelectedOwnerIntakeAuthorizationProducerCredentials.forAuthorize(
                                  originalCreatorCredential)))
                      .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                      .authorizeSelectedOwnerIntake(
                          SelectedOwnerIntakeAuthorizationProducerProtoCodec.toRequest(request)));
      return SelectedOwnerIntakeAuthorizationProducerProtoCodec.fromResponse(request, response);
    } catch (StatusRuntimeException unavailable) {
      // Remote diagnostics are not trusted to exclude credential-bearing request data.
      throw Status.fromCode(unavailable.getStatus().getCode())
          .withDescription("Account selected-owner intake authorization denied or unavailable")
          .asRuntimeException();
    } catch (IllegalArgumentException malformed) {
      throw new IllegalStateException(
          "Account returned invalid selected-owner intake authorization evidence");
    }
  }

  private String peer() {
    return "spiffe://firemud/ns/" + namespace + "/sa/account-service";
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
  protected AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc
          .AccountSelectedOwnerIntakeAuthorizationProducerServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer()))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer()))
        .withMaxInboundMessageSize(
            SelectedOwnerIntakeAuthorizationProducerProtoCodec.MAX_WIRE_BYTES)
        .withCompression("gzip");
  }
}
