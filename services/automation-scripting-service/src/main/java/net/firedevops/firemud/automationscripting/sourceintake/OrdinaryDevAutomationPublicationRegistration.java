package net.firedevops.firemud.automationscripting.sourceintake;

import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.automationscripting.v1.AutomationScriptingServiceGrpc;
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
import org.jooq.DSLContext;

/**
 * Explicit unstarted listener for Automation Scripting's part of one playable-dev publication:
 * retain the proven-empty selected content, read it back, and report its digest. Default-off; it
 * never serves the ordinary Automation Scripting API.
 */
public final class OrdinaryDevAutomationPublicationRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevAutomationPublicationRegistration() {}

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
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev Automation Scripting publication");
    Objects.requireNonNull(dsl);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(accountEndpoint);
    endpoints.setWorldManagementService(worldEndpoint);
    var channels = new GrpcChannelFactory();
    return OrdinaryDevPrivateListener.open(clients -> {
      var repository = new AutomationEmptySelectedSourceIntakeRepository(dsl);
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
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.AUTOMATION_PUBLICATION,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          List.of(
              new AutomationSelectedSourceIntakeCommandGrpcService(
                      new AutomationEmptySelectedSourceIntakeService(
                          repository, account, world, NAMESPACE),
                      NAMESPACE)
                  .bindService(),
              new AutomationSelectedSourceIntakeTerminalReadGrpcService(
                      new AutomationEmptySelectedSourceIntakeTerminalReadService(
                          repository, NAMESPACE))
                  .bindService(),
              digestOnly(
                  new AutomationSelectedEmptyPublicationDigestGrpcReceiver(
                      new AutomationSelectedEmptyPublicationDigestService(NAMESPACE, repository),
                      NAMESPACE,
                      Objects.requireNonNull(meters)))));
    });
  }

  /** Only the generated digest method, never a second full Automation Scripting service. */
  private static ServerServiceDefinition digestOnly(
      AutomationSelectedEmptyPublicationDigestGrpcReceiver receiver) {
    return ServerServiceDefinition.builder(AutomationScriptingServiceGrpc.SERVICE_NAME)
        .addMethod(
            AutomationScriptingServiceGrpc.getGetDraftDesignDigestMethod(),
            ServerCalls.asyncUnaryCall(receiver::getDraftDesignDigest))
        .build();
  }
}
