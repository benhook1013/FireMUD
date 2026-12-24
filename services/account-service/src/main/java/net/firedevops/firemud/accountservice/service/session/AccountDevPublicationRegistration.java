package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.automation.sourceintake.AutomationSelectedSourceIntakeTerminalReadClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.entity.sourceintake.GrpcEntitySelectedSourceIntakeTerminalReadClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.gamedesign.GrpcSelectedOwnerIntakeSourceClient;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeTerminalReadClient;
import net.firedevops.firemud.common.gamelogic.GameplayRuleSourceReadClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.common.publication.WorldPublicationTerminalReadClient;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit unstarted listener for Account's part of one playable-dev publication. Game Design
 * orders with the creator credential and asks for settlement; every other caller only reads what
 * Account still holds. Each existing owner checks its own exact peer.
 */
final class AccountDevPublicationRegistration {
  private AccountDevPublicationRegistration() {}

  /** Private listeners of the owners whose sources and terminals Account reads itself. */
  record OwnerEndpoints(
      String gameDesign, String gameLogic, String world, String entity, String automation) {
    OwnerEndpoints {
      OrdinaryDevPrivateListener.requireOwnerEndpoint("game-design-service", gameDesign);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("game-logic-service", gameLogic);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("world-management-service", world);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("entity-management-service", entity);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("automation-scripting-service", automation);
    }

    private ServiceEndpointsProperties properties() {
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setGameDesignService(gameDesign);
      endpoints.setGameLogicService(gameLogic);
      endpoints.setWorldManagementService(world);
      endpoints.setEntityManagementService(entity);
      endpoints.setAutomationScriptingService(automation);
      return endpoints;
    }
  }

  static OrdinaryDevPrivateListener createUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      AccountControlUiActorService actors,
      AccountControlUiCoordination registry,
      AccountHostedTermsService terms,
      DraftAuthorizationFenceRepository fences,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Clock clock,
      OwnerEndpoints owners,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, privateAddress);
    String ns = DevOperatorAction.NAMESPACE;
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev Account publication");
    Objects.requireNonNull(actors);
    Objects.requireNonNull(terms);
    Objects.requireNonNull(fences);
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var endpoints = owners.properties();
    var channels = new GrpcChannelFactory();
    return OrdinaryDevPrivateListener.open(clients -> {
      var rules =
          clients.open(
              new GameplayRuleSourceReadClient(endpoints, requiredTls, channels, ns),
              GameplayRuleSourceReadClient::init);
      var rulesTerminal =
          clients.open(
              new GameLogicIntakeTerminalReadClient(endpoints, requiredTls, channels, ns),
              GameLogicIntakeTerminalReadClient::init);
      var selection =
          clients.open(
              new AuthoredDraftPublishSelectionReadClient(endpoints, requiredTls, channels, ns),
              AuthoredDraftPublishSelectionReadClient::init);
      var gameDesignTerminal =
          clients.open(
              new GameDesignPublicationTerminalClient(endpoints, requiredTls, channels, ns),
              GameDesignPublicationTerminalClient::init);
      var worldTerminal =
          clients.open(
              new WorldPublicationTerminalReadClient(endpoints, requiredTls, channels, ns),
              WorldPublicationTerminalReadClient::init);
      var ownerSource =
          clients.open(
              new GrpcSelectedOwnerIntakeSourceClient(endpoints, requiredTls, channels, ns),
              GrpcSelectedOwnerIntakeSourceClient::init);
      var automationTerminal =
          clients.open(
              new AutomationSelectedSourceIntakeTerminalReadClient(
                  endpoints, requiredTls, channels, ns),
              AutomationSelectedSourceIntakeTerminalReadClient::init);
      var entityTerminal =
          clients.open(
              new GrpcEntitySelectedSourceIntakeTerminalReadClient(
                  endpoints, requiredTls, channels, ns),
              GrpcEntitySelectedSourceIntakeTerminalReadClient::init);

      var ruleIntakes = new AccountGameLogicIntakeAuthorizationRepository(dsl);
      var ownerIntakes = new AccountSelectedOwnerIntakeSourceReservationRepository(dsl);
      var publications = new AccountPublicationAuthorizationRepository(dsl);
      return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
          true,
          ns,
          privateAddress,
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.ACCOUNT_PUBLICATION,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          List.of(
              new AccountGameLogicIntakeAuthorizationGrpcService(
                      new AccountGameLogicIntakeAuthorizationService(
                          actors, fences, ruleIntakes, rules, transactions, ns),
                      terms,
                      ns)
                  .bindService(),
              new AccountGameLogicIntakeSourceReadGrpcService(
                      new AccountGameLogicIntakeSourceReadService(
                          ruleIntakes, registry, transactions, clock, ns),
                      ns)
                  .bindService(),
              new AccountGameLogicIntakeAuthorizationReadGrpcService(
                      new AccountGameLogicIntakeAuthorizationReadService(
                          ruleIntakes, transactions, ns),
                      ns)
                  .bindService(),
              new AccountGameLogicIntakeSettlementGrpcService(
                      new AccountGameLogicIntakeSettlementService(
                          ruleIntakes, rulesTerminal, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedDraftPublicationOrderGrpcService(
                      new AccountSelectedDraftPublicationOrderService(
                          selection,
                          new AccountPublicationAuthorizationService(actors, fences, publications),
                          ns),
                      terms,
                      ns)
                  .bindService(),
              new AccountPublicationAuthorizationReadGrpcService(
                      new AccountPublicationAuthorizationReadService(
                          publications, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedPublicationSettlementGrpcService(
                      new AccountSelectedDraftPublicationSettlementService(
                          publications, gameDesignTerminal, worldTerminal, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedOwnerIntakeAuthorizationProducerGrpcService(
                      new AccountSelectedOwnerIntakeAuthorizationService(
                          actors, fences, ownerIntakes, ownerSource, transactions, ns),
                      terms,
                      ns)
                  .bindService(),
              new AccountSelectedOwnerIntakeSourceReadGrpcService(
                      new AccountSelectedOwnerIntakeSourceReadService(
                          ownerIntakes, registry, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedOwnerIntakeAuthorizationReadGrpcService(
                      new AccountSelectedOwnerIntakeAuthorizationReadService(
                          ownerIntakes, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedOwnerIntakeWorldClosureAuthorizationReadGrpcService(
                      new AccountSelectedOwnerIntakeWorldClosureAuthorizationReadService(
                          ownerIntakes, transactions, ns),
                      ns)
                  .bindService(),
              new AccountSelectedOwnerIntakeSettlementGrpcService(
                      new AccountSelectedOwnerIntakeSettlementService(
                          ownerIntakes, automationTerminal, entityTerminal, transactions, ns),
                      ns)
                  .bindService()));
    });
  }
}
