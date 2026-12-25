package net.firedevops.firemud.entitymanagement.sourceintake;

import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeAuthorizationGrpcClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.WorldSelectedOwnerInventoryGrpcClient;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.entitymanagement.v1.EntityManagementServiceGrpc;
import org.jooq.DSLContext;

/**
 * Explicit unstarted listener for Entity Management's part of one playable-dev publication: retain
 * the proven-empty selected content, read it back, and report its digest. Default-off; it never
 * serves the ordinary Entity Management API.
 */
public final class OrdinaryDevEntityPublicationRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevEntityPublicationRegistration() {}

  public static OrdinaryDevPrivateListener createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      MeterRegistry meters,
      String accountEndpoint,
      String worldEndpoint,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    OrdinaryDevPrivateListener.requireOwnerEndpoint("account-service", accountEndpoint);
    OrdinaryDevPrivateListener.requireOwnerEndpoint("world-management-service", worldEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev Entity Management publication");
    Objects.requireNonNull(dsl);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(accountEndpoint);
    endpoints.setWorldManagementService(worldEndpoint);
    var channels = new GrpcChannelFactory();
    return OrdinaryDevPrivateListener.open(clients -> {
      var repository = new EntityEmptySelectedSourceIntakeRepository(dsl);
      var account =
          clients.open(
              new AccountSelectedOwnerIntakeAuthorizationGrpcClient(
                  endpoints, requiredTls, channels, NAMESPACE),
              AccountSelectedOwnerIntakeAuthorizationGrpcClient::init);
      var world =
          clients.open(
              new WorldSelectedOwnerInventoryGrpcClient(
                  endpoints, requiredTls, channels, NAMESPACE),
              WorldSelectedOwnerInventoryGrpcClient::init);
      return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
          true,
          NAMESPACE,
          address,
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.ENTITY_PUBLICATION,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          List.of(
              new EntitySelectedSourceIntakeCommandGrpcService(
                      new EntityEmptySelectedSourceIntakeService(
                          NAMESPACE, repository, account, world),
                      NAMESPACE)
                  .bindService(),
              new EntitySelectedSourceIntakeTerminalReadGrpcService(
                      new EntityEmptySelectedSourceIntakeTerminalReadService(repository, NAMESPACE))
                  .bindService(),
              digestOnly(
                  new EntitySelectedEmptyPublicationDigestGrpcReceiver(
                      new EntitySelectedEmptyPublicationDigestService(NAMESPACE, repository),
                      NAMESPACE,
                      Objects.requireNonNull(meters)))));
    });
  }

  /** Only the generated digest method, never a second full Entity Management service. */
  private static ServerServiceDefinition digestOnly(
      EntitySelectedEmptyPublicationDigestGrpcReceiver receiver) {
    return ServerServiceDefinition.builder(EntityManagementServiceGrpc.SERVICE_NAME)
        .addMethod(
            EntityManagementServiceGrpc.getGetDraftDesignDigestMethod(),
            ServerCalls.asyncUnaryCall(receiver::getDraftDesignDigest))
        .build();
  }
}
