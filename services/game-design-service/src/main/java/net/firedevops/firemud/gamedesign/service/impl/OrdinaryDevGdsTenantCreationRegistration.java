package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamedesign.client.AccountTenantCreationCurrentAuthorizationClient;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit unstarted tenant creation listener. The original authorization stays Account-owned. */
public final class OrdinaryDevGdsTenantCreationRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGdsTenantCreationRegistration() {}

  public static Components createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String accountAuthorizationEndpoint,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    if (accountAuthorizationEndpoint == null
        || !accountAuthorizationEndpoint.matches(
            "(?:localhost|127\\.0\\.0\\.1|account-service"
                + "(?:\\.playable-dev(?:\\.svc(?:\\.cluster\\.local)?)?)?):[1-9][0-9]{0,4}")
        || Integer.parseInt(
                accountAuthorizationEndpoint.substring(
                    accountAuthorizationEndpoint.lastIndexOf(':') + 1))
            > 65535) {
      throw new IllegalArgumentException(
          "Explicit private Account tenant authorization endpoint required");
    }
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(accountAuthorizationEndpoint);
    var channels =
        new GrpcChannelFactory() {
          @Override
          public ManagedChannel buildChannel(
              String target, int defaultPort, CommonGrpcClientProperties props, boolean keepAlive)
              throws SSLException {
            return buildChannelWithoutRetries(target, defaultPort, props, keepAlive);
          }
        };
    var authorization =
        new AccountTenantCreationCurrentAuthorizationClient(
            endpoints,
            FileBackedMtls.require(tls, "Ordinary dev tenant authorization"),
            channels,
            NAMESPACE);
    try {
      authorization.init();
      var owner =
          new AccountAuthorizedTenantCreationService(
              authorization,
              new GameTenantCreationRepository(dsl, new GameRepository(dsl)),
              new GameTenantCreationOriginalOutcomeRepository(dsl),
              new AccountAuthorizedTenantCreationRepository(dsl),
              transactions);
      var receiver = new AccountAuthorizedTenantCreationGrpcService(owner, NAMESPACE);
      var server =
          OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
              true,
              NAMESPACE,
              address,
              OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_TENANT_CREATION,
              keys,
              trust,
              logging,
              metrics,
              tracing,
              List.of(
                  ServerInterceptors.interceptForward(
                      receiver, new OrdinaryDevGdsReadRoleGuard("account-service"))));
      return new Components(server, authorization);
    } catch (IOException | RuntimeException failure) {
      try {
        authorization.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  public record Components(
      Server server, AccountTenantCreationCurrentAuthorizationClient authorization)
      implements AutoCloseable {
    @Override
    public void close() throws IOException {
      server.shutdownNow();
      authorization.close();
    }
  }
}
