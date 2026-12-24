package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.ManagedChannel;
import java.io.IOException;
import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** Starts Game Design's private first-walk listeners in {@code playable-dev}. Default off. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkGameDesignConfiguration {
  static final String SERVICE = "game-design-service";
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String ACCOUNT = "account-service";
  private static final String PENDING_READ =
      "firemud.game-design.pending-world-launch-read.enabled";

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    if (environment.getProperty(PENDING_READ, Boolean.class, false)) {
      throw FirstWalkWorkload.refused(PENDING_READ + " is another owner of the same read");
    }
    return FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
  }

  /** Account's redeemed-operation projection stays on Account's ordinary mTLS server. */
  @Bean(initMethod = "init", destroyMethod = "close")
  StartSessionRedeemedOperationProjectionClient firstWalkRedeemedOperations(
      FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint(ACCOUNT, 6565));
    return new StartSessionRedeemedOperationProjectionClient(
        endpoints, workload.tls(), new GrpcChannelFactory(), NS);
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  CanonicalGameInstanceLaunchAssociationClient firstWalkGameSessionLaunches(
      FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameSessionService(
        FirstWalkWorkload.endpoint(
            "game-session-service", FirstWalkPorts.GAME_SESSION_LAUNCH_READ));
    return new CanonicalGameInstanceLaunchAssociationClient(
        endpoints, workload.tls(), new GrpcChannelFactory(), NS);
  }

  /** Without it Game Design denies World's read of a pending launch. */
  @Bean
  PendingWorldLaunchReadAuthorizer pendingWorldLaunchReadAuthorizer(
      @Qualifier("firstWalkRedeemedOperations")
          StartSessionRedeemedOperationProjectionClient account,
      @Qualifier("firstWalkGameSessionLaunches")
          CanonicalGameInstanceLaunchAssociationClient gameSession) {
    return new PendingWorldLaunchReadAuthorizer(NS, account, gameSession);
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  FirstWalkListeners firstWalkListeners(
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameDesignGrpcService gameDesign,
      CompleteLaunchBindingService completeBindings,
      PublishedReleaseBundleService releases,
      @Qualifier("firstWalkRedeemedOperations")
          StartSessionRedeemedOperationProjectionClient redeemedOperations,
      ObjectMapper mapper)
      throws IOException {
    var world =
        FirstWalkWorkload.endpoint("world-management-service", FirstWalkPorts.WORLD_AUTHORING);
    var accountPublication =
        FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_PUBLICATION);
    var publication =
        new OrdinaryDevGdsReviewedDraftRegistration.PublicationInputs(
            accountPublication,
            FirstWalkWorkload.endpoint("game-logic-service", FirstWalkPorts.GAME_LOGIC_PUBLICATION),
            FirstWalkWorkload.endpoint(
                "entity-management-service", FirstWalkPorts.ENTITY_PUBLICATION),
            FirstWalkWorkload.endpoint(
                "automation-scripting-service", FirstWalkPorts.AUTOMATION_PUBLICATION),
            workload.setting("public-asset-origin"));
    var tls = workload.tls();
    return FirstWalkListeners.start(listeners -> {
      var tenants =
          listeners.own(
              OrdinaryDevGdsTenantCreationRegistration.createUnstarted(
                  true,
                  NS,
                  workload.address(FirstWalkPorts.GAME_DESIGN_TENANT_CREATION),
                  workload.keys(),
                  workload.trust(),
                  workload.logging(),
                  workload.metrics(),
                  workload.tracing(),
                  dsl,
                  transactions,
                  FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_TENANT_AUTHORIZATION),
                  tls));
      listeners.add(tenants.server());
      ManagedChannel custody =
          new GrpcChannelFactory()
              .buildChannelWithoutRetries(
                  FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY),
                  FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY,
                  tls,
                  true);
      listeners.own(custody::shutdownNow);
      listeners.add(
          DevInitialDraftCreationManualFactory.createUnregisteredServer(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_INITIAL_DRAFT),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              custody));
      listeners.add(
          OrdinaryDevAuthoredSourceDeliveryFactory.createUnstartedDelivery(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_SOURCE_DELIVERY),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              world,
              tls,
              dsl,
              transactions,
              custody));
      listeners.add(
          OrdinaryDevGdsSourceReadRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_SOURCE_READ),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions));
      listeners.add(
          OrdinaryDevGdsReviewedDraftRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_REVIEWED_DRAFT),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              world,
              FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_DRAFT_ORDER),
              publication,
              tls));
      listeners.add(
          OrdinaryDevGdsPublicationRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_PUBLICATION),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              accountPublication,
              tls));
      listeners.add(
          OrdinaryDevGdsLaunchReadRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_DESIGN_LAUNCH_READ),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              gameDesign,
              completeBindings,
              releases,
              redeemedOperations,
              mapper));
    });
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
