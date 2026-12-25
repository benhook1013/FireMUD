package net.firedevops.firemud.gamelogic.sourceintake;

import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeAuthorizationReadClient;
import net.firedevops.firemud.common.gamelogic.GameplayRuleSourceReadClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.common.security.PublicationReadGuard;
import net.firedevops.firemud.gamelogic.service.impl.GameLogicDraftDesignDigestServiceImpl;
import net.firedevops.firemud.gamelogic.service.impl.GameLogicGrpcService;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit unstarted listener for Game Logic's part of one playable-dev publication: retain the
 * selected gameplay rules, read them back, and report their digest. Default-off; it never serves
 * the ordinary Game Logic API.
 */
public final class OrdinaryDevGameLogicPublicationRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGameLogicPublicationRegistration() {}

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
      PlatformTransactionManager transactions,
      MeterRegistry meters,
      String accountEndpoint,
      String gameDesignEndpoint,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    OrdinaryDevPrivateListener.requireOwnerEndpoint("account-service", accountEndpoint);
    OrdinaryDevPrivateListener.requireOwnerEndpoint("game-design-service", gameDesignEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev Game Logic publication");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    Objects.requireNonNull(meters);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(accountEndpoint);
    endpoints.setGameDesignService(gameDesignEndpoint);
    var channels = new GrpcChannelFactory();
    return OrdinaryDevPrivateListener.open(clients -> {
      var repository = new GameLogicGameplayRuleIntakeRepository(dsl);
      var account =
          clients.open(
              new GameLogicIntakeAuthorizationReadClient(
                  endpoints, requiredTls, channels, NAMESPACE),
              GameLogicIntakeAuthorizationReadClient::init);
      var gameDesign =
          clients.open(
              new GameplayRuleSourceReadClient(endpoints, requiredTls, channels, NAMESPACE),
              GameplayRuleSourceReadClient::init);
      return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
          true,
          NAMESPACE,
          address,
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.GAME_LOGIC_PUBLICATION,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          List.of(
              new GameLogicGameplayRuleIntakeGrpcService(
                      new GameLogicGameplayRuleIntakeService(
                          repository, transactions, account, gameDesign, NAMESPACE),
                      NAMESPACE)
                  .bindService(),
              new GameLogicGameplayRuleIntakeTerminalReadGrpcService(
                      new GameLogicGameplayRuleIntakeTerminalReadService(repository, NAMESPACE),
                      NAMESPACE)
                  .bindService(),
              digestOnly(repository, meters)));
    });
  }

  /** Only the generated digest method; every other Game Logic dependency stays absent. */
  private static ServerServiceDefinition digestOnly(
      GameLogicGameplayRuleIntakeRepository repository, MeterRegistry meters) {
    var reader =
        new GameLogicGrpcService(
            null,
            null,
            null,
            null,
            null,
            null,
            new GameLogicDraftDesignDigestServiceImpl(
                new GameLogicPublicationSourceReadService(repository, NAMESPACE)),
            null,
            meters,
            new PublicationReadGuard(NAMESPACE));
    return ServerServiceDefinition.builder(GameLogicServiceGrpc.SERVICE_NAME)
        .addMethod(
            GameLogicServiceGrpc.getGetDraftDesignDigestMethod(),
            ServerCalls.asyncUnaryCall(reader::getDraftDesignDigest))
        .build();
  }
}
