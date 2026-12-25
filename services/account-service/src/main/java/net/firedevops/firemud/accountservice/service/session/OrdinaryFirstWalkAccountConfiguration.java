package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftSourceCompositionService;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftTerminalReconciliationService;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.client.GameDesignAuthorizedTenantCreationClient;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient;
import net.firedevops.firemud.accountservice.config.AccountProtectedJwksSourceConfiguration;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentPolicySource;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionBirthRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.account.startsession.GrpcAccountInitialAdmissionSettlementReadClient;
import net.firedevops.firemud.common.authoring.GameDesignDraftTerminalReadClient;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.GrpcOriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionActivationTerminalReadClient;
import net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminalReadClient;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Starts Account's private first-walk listeners in {@code playable-dev} once its signer is ACTIVE.
 * Default off. {@link OrdinaryFirstWalkAccountOwners} supplies who may sign, accept terms and sign
 * in. The ordinary receivers players and other services call keep their own switches, and startup
 * refuses by name while one of those is off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
@Import({AccountProtectedJwksSourceConfiguration.class, OrdinaryFirstWalkAccountOwners.class})
class OrdinaryFirstWalkAccountConfiguration {
  static final String SERVICE = "account-service";
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String GAME_DESIGN = "game-design-service";
  private static final String GAME_SESSION = "game-session-service";
  private static final String WORLD = "world-management-service";
  private static final String ENTITY = "entity-management-service";
  private static final int ORDINARY_PORT = 6565;
  private static final long OPERATOR_GRANT_MILLIS = 30_000L;
  private static final int EXPIRED_OPERATIONS_PER_SWEEP = 32;

  /** One local AOF sync and at least one replica, as agreed for playable-dev. */
  private static final AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements
      ACKNOWLEDGEMENTS =
          new AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements(1, 1, 1000);

  /** One small disposable tenant: the policy's own session cap, one instance and 64 MiB. */
  private static final DemoTenantEntitlementRequest.Quotas QUOTAS =
      new DemoTenantEntitlementRequest.Quotas(16, 1, 64L * 1024 * 1024);

  private static final int MAXIMUM_CAPACITY_REFUSALS = 16;

  /** Everything else Account must serve for one person to sign in, play and be launched into. */
  static final List<String> SWITCHES =
      List.of(
          "firemud.account.jwt-signer.lifecycle.enabled",
          "firemud.account.jwt-signer.materialization.enabled",
          "firemud.account.jwt-readiness.validation.enabled",
          "firemud.account.public-jwks-read.enabled",
          "firemud.account.gameplay-login.enabled",
          "firemud.account.canonical-realm-admission.enabled",
          "firemud.account.actor-staging-eligibility.enabled",
          "firemud.account.start-session-operator-authorization.enabled");

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    var workload = FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
    if (environment.getProperty(
        "firemud.account.checkout-receiving.enabled", Boolean.class, false)) {
      throw FirstWalkWorkload.refused("checkout receiving is another owner of the same sign-in");
    }
    var off =
        SWITCHES.stream()
            .filter(name -> !environment.getProperty(name, Boolean.class, false))
            .toList();
    if (!off.isEmpty()) {
      throw FirstWalkWorkload.refused("these Account switches are off: " + String.join(", ", off));
    }
    return workload;
  }

  @Bean(destroyMethod = "close")
  LettuceAccountCoordinationPinnedConnectionProvider firstWalkCoordinationConnections(
      FirstWalkWorkload workload) {
    return AccountFirstWalkCoordination.open(workload);
  }

  /** Only the two scripts these owners run; not a bean, so no other catalog user sees it. */
  private static RedisScriptCatalog coordinationScripts() {
    return RedisScriptCatalog.fromContributions(
        List.of(
            contribution(AccountControlUiRegistryContract.descriptor()),
            contribution(AccountTenantCreationAdmissionRedisContract.descriptor())));
  }

  @Bean
  AccountControlUiCoordination firstWalkControlUiRegistry(
      LettuceAccountCoordinationPinnedConnectionProvider firstWalkCoordinationConnections) {
    return new AccountControlUiCoordination(
        firstWalkCoordinationConnections, ACKNOWLEDGEMENTS, coordinationScripts());
  }

  @Bean
  AccountControlUiIssuanceRepository firstWalkIssuances(DSLContext dsl) {
    return new AccountControlUiIssuanceRepository(dsl);
  }

  /** The shared inputs of the issuer and of tenant creation. */
  record Sources(
      DraftAuthorizationFenceRepository fences,
      IndividualCreatorPartyRepository parties,
      AccountRecentReauthenticationRepository recent,
      AccountRecentReauthenticationPolicyRepository recentPolicies,
      AccountControlUiAuthority authority,
      AccountDevHumanIssuerManualFactory.Owners owners,
      AccountDevFirstHumanOwner firstHuman) {}

  @Bean
  @DependsOnDatabaseInitialization
  Sources firstWalkAccountSources(
      FirstWalkWorkload workload,
      Environment environment,
      AccountServiceImpl primary,
      AccountRepository accounts,
      AccountAuthoritySourceEvidenceRepository upstream,
      AccountAuthorityGenerationRepository generations,
      AccountAuthorityOutboxRepository outbox,
      AccountPlatformRestrictionBirthRepository restrictionBirths,
      FreshTenantIdentityAssociationRepository identities,
      AccountTenantCreationBootstrapOperationRepository bootstrapOperations,
      AccountTenantCreationBootstrapService bootstraps,
      AccountDevCreatorTermsInstallation creatorTerms,
      DSLContext dsl,
      AccountControlUiIssuanceRepository issuances,
      AccountControlUiSignerOwner signers,
      AccountControlUiCoordination registry,
      AccountJwtJwksTrustedSource jwks,
      AccountCredentialAbuseService abuse,
      PlatformTransactionManager transactions) {
    var clock = Clock.systemUTC();
    var terms = creatorTerms.hostedTerms();
    var fences = new DraftAuthorizationFenceRepository(dsl);
    var parties = new IndividualCreatorPartyRepository(dsl, identities, bootstrapOperations);
    var recent = new AccountRecentReauthenticationRepository(dsl);
    var recentPolicies = new AccountRecentReauthenticationPolicyRepository(dsl);
    new TransactionTemplate(transactions)
        .executeWithoutResult(ignored -> recentPolicies.installInitialForGameCreation());
    var restrictions =
        new AccountPlatformRestrictionOperationRepository(
            dsl, generations, outbox, upstream, restrictionBirths);
    var drafts =
        new AccountDraftSourceCompositionService(dsl, parties, bootstraps, terms, upstream);
    primary.warmGuardedPrimaryCredentialVerification();
    var owners =
        AccountDevHumanIssuerManualFactory.create(
            true,
            NS,
            primary,
            accounts,
            upstream,
            generations,
            restrictions,
            drafts,
            dsl,
            issuances,
            fences,
            signers,
            new AccountControlUiResponseCryptography(
                new AccountControlUiKeyring(workload.directory("control-ui-keyring")), clock),
            registry,
            jwks,
            abuse,
            new AccountCredentialAdmissionCoordinator(
                abuse,
                new AccountCredentialAdmissionReservationRepository(dsl),
                abuse::settleRetainedFailure,
                transactions),
            recent,
            recentPolicies,
            transactions,
            clock,
            environment.getProperty("firemud.auth.session-safety-margin-ms", Long.class, 300_000L));
    return new Sources(
        fences,
        parties,
        recent,
        recentPolicies,
        new AccountControlUiAuthority(drafts, accounts, upstream, restrictions, dsl),
        owners,
        new AccountDevFirstHumanOwner(
            true,
            NS,
            primary,
            accounts,
            restrictions,
            // Kubernetes swaps mounted files behind this link; its target is the protected folder.
            () ->
                new AccountFreshEnrollmentPolicySource(
                    workload.directory("account-enrollment-policy").resolve("..data")),
            dsl,
            transactions));
  }

  @Bean
  AccountControlUiActorService firstWalkControlUiActors(Sources sources) {
    return sources.owners().actors();
  }

  @Bean(destroyMethod = "close")
  AccountFirstWalkServing firstWalkListeners(
      FirstWalkWorkload workload,
      AccountFirstWalkSigner signer,
      Sources sources,
      AccountControlUiIssuanceRepository issuances,
      AccountControlUiCoordination registry,
      LettuceAccountCoordinationPinnedConnectionProvider firstWalkCoordinationConnections,
      AccountTenantCreationAdmissionCoordinationQualification qualification,
      AccountDevCreatorTermsInstallation creatorTerms,
      AccountStartSessionOperatorAuthorizationService startSession,
      FreshTenantIdentityAssociationRepository identities,
      AccountAuthorityGenerationRepository generations,
      AccountTenantCreationBootstrapService bootstraps,
      AccountInitialTenantBillingOwnerRepository billingOwners,
      AccountAuditOutboxRepository audits,
      AccountDemoTenantEntitlementRepository demos,
      DSLContext dsl,
      PlatformTransactionManager transactions)
      throws IOException {
    var terms = creatorTerms.hostedTerms();
    var clock = Clock.systemUTC();
    var actors = sources.owners().actors();
    var reauthentication = sources.owners().reauthentication();
    var intents = new AccountTenantCreationIntentRepository(dsl, sources.recent());
    var admissions = new AccountTenantCreationAdmissionRepository(dsl);
    var orders = new AccountTenantCreationSourceOrderRepository(dsl, sources.fences());
    var capture =
        new AccountTenantCreationOwnerSourceCapture(
            dsl,
            sources.authority(),
            issuances,
            admissions,
            terms,
            reauthentication,
            sources.recentPolicies());
    var dispatches =
        new AccountTenantCreationDispatchRepository(
            dsl, intents, admissions, orders, issuances, actors, capture, transactions);
    var admission =
        new AccountTenantCreationAdmissionOwner(
            NS,
            dsl,
            intents,
            admissions,
            issuances,
            actors,
            reauthentication,
            new AccountTenantCreationAdmissionRedisClient(
                firstWalkCoordinationConnections,
                ACKNOWLEDGEMENTS,
                coordinationScripts(),
                qualification,
                workload.setting("coordination-binding-id"),
                clock),
            capture,
            orders,
            new AccountTenantCreationAuthorizationPreparation(
                dsl, intents, admissions, issuances, actors, capture, orders, transactions),
            transactions);
    var completion =
        new AccountTenantCreationCompletionOwner(
            dsl,
            intents,
            admissions,
            orders,
            issuances,
            actors,
            capture,
            identities,
            generations,
            bootstraps,
            sources.parties(),
            billingOwners,
            reauthentication,
            sources.recent(),
            audits,
            transactions);
    var policy =
        new AccountDevNonpaidCompletionPolicy(
            true,
            NS,
            QUOTAS,
            MAXIMUM_CAPACITY_REFUSALS,
            demos,
            new AccountCapacityRefusalBudgetRepository(dsl));
    var operatorOwner = new AtomicReference<AccountDevOperatorAuthority>();
    var listeners =
        FirstWalkListeners.compose(composed -> {
          composed.add(
              AccountDevDraftOrderRegistration.createUnstarted(
                  true,
                  NS,
                  workload.address(FirstWalkPorts.ACCOUNT_DRAFT_ORDER),
                  workload.keys(),
                  workload.trust(),
                  workload.logging(),
                  workload.metrics(),
                  workload.tracing(),
                  actors,
                  terms,
                  sources.fences(),
                  transactions));
          composed.add(
              AccountDevPublicationRegistration.createUnstarted(
                  true,
                  NS,
                  workload.address(FirstWalkPorts.ACCOUNT_PUBLICATION),
                  workload.keys(),
                  workload.trust(),
                  workload.logging(),
                  workload.metrics(),
                  workload.tracing(),
                  actors,
                  registry,
                  terms,
                  sources.fences(),
                  dsl,
                  transactions,
                  clock,
                  new AccountDevPublicationRegistration.OwnerEndpoints(
                      FirstWalkWorkload.endpoint(
                          GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_PUBLICATION),
                      FirstWalkWorkload.endpoint(
                          "game-logic-service", FirstWalkPorts.GAME_LOGIC_PUBLICATION),
                      FirstWalkWorkload.endpoint(WORLD, FirstWalkPorts.WORLD_AUTHORING),
                      FirstWalkWorkload.endpoint(ENTITY, FirstWalkPorts.ENTITY_PUBLICATION),
                      FirstWalkWorkload.endpoint(
                          "automation-scripting-service", FirstWalkPorts.AUTOMATION_PUBLICATION)),
                  workload.tls()));
          var expiredLaunches =
              launchProtection(composed, workload, dsl, transactions, startSession);
          composed.add(
              AccountDevTenantAuthorizationManualFactory.openUnstarted(
                  true,
                  NS,
                  workload.address(FirstWalkPorts.ACCOUNT_TENANT_AUTHORIZATION),
                  workload.keys(),
                  workload.trust(),
                  dsl,
                  intents,
                  admissions,
                  orders,
                  issuances,
                  actors,
                  capture,
                  sources.recent(),
                  terms,
                  transactions));
          var operator =
              AccountDevOperatorManualFactory.create(
                  true,
                  NS,
                  workload.address(FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY),
                  workload.keys(),
                  workload.trust(),
                  dsl,
                  actors,
                  sources.fences(),
                  terms,
                  transactions,
                  clock,
                  OPERATOR_GRANT_MILLIS,
                  channel(
                      composed, workload, GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_INITIAL_DRAFT),
                  channel(composed, workload, ENTITY, ORDINARY_PORT),
                  channel(
                      composed, workload, GAME_SESSION, FirstWalkPorts.GAME_SESSION_LAUNCH_READ),
                  expiredLaunches,
                  startSession);
          operatorOwner.set(operator.owner());
          composed.add(operator.unstartedServer());

          var tenantEndpoint = new ServiceEndpointsProperties();
          tenantEndpoint.setGameDesignService(
              FirstWalkWorkload.endpoint(GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_TENANT_CREATION));
          var terminals = new ServiceEndpointsProperties();
          terminals.setGameDesignService(
              FirstWalkWorkload.endpoint(GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_SOURCE_READ));
          terminals.setWorldManagementService(
              FirstWalkWorkload.endpoint(WORLD, FirstWalkPorts.WORLD_AUTHORING));
          var assignmentSource = new ServiceEndpointsProperties();
          assignmentSource.setGameSessionService(
              FirstWalkWorkload.endpoint(
                  GAME_SESSION, FirstWalkPorts.GAME_SESSION_ASSIGNMENT_SOURCE));
          var tls = workload.tls();
          var channels = new GrpcChannelFactory();
          var outcomes =
              composed.open(
                  new GameDesignOriginalTenantCreationOutcomeClient(
                      tenantEndpoint, tls, channels, NS),
                  GameDesignOriginalTenantCreationOutcomeClient::init);
          var tenants =
              new AccountTenantCreationCoordinator(
                  admission,
                  dispatches,
                  composed.open(
                      new GameDesignAuthorizedTenantCreationClient(
                          tenantEndpoint, tls, channels, NS),
                      GameDesignAuthorizedTenantCreationClient::init),
                  outcomes,
                  completion,
                  orders,
                  transactions);
          var human =
              composed.own(
                  AccountDevHumanIssuerManualFactory.openUnstarted(
                      true,
                      NS,
                      FirstWalkWorkload.operatorAddress(FirstWalkPorts.ACCOUNT_OPERATOR),
                      workload.keys(),
                      workload.operatorTrust(),
                      sources.owners(),
                      sources.firstHuman(),
                      creatorTerms,
                      tenants,
                      policy,
                      dispatches,
                      outcomes,
                      operator.owner(),
                      dsl,
                      transactions,
                      channels,
                      tls,
                      FirstWalkWorkload.endpoint(
                          GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_INITIAL_DRAFT),
                      FirstWalkWorkload.endpoint(
                          GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_SOURCE_DELIVERY),
                      FirstWalkWorkload.endpoint(
                          GAME_DESIGN, FirstWalkPorts.GAME_DESIGN_REVIEWED_DRAFT),
                      new AccountDraftTerminalReconciliationService(
                          sources.fences(),
                          transactions,
                          composed.open(
                              new GameDesignDraftTerminalReadClient(terminals, tls, channels, NS),
                              GameDesignDraftTerminalReadClient::init),
                          composed.open(
                              new WorldDraftTerminalReadClient(terminals, tls, channels, NS),
                              WorldDraftTerminalReadClient::init),
                          NS),
                      composed.open(
                          new CanonicalGameplayAdmissionDecisionReadClient(
                              assignmentSource, tls, channels, NS),
                          CanonicalGameplayAdmissionDecisionReadClient::init)));
          composed.add(human.unstartedServer());
        });
    return new AccountFirstWalkServing(
        signer::active,
        listeners,
        after -> operatorOwner.get().settleExpired(after, EXPIRED_OPERATIONS_PER_SWEEP));
  }

  /** Opens the launch receivers; returns the recovery that shares their two World clients. */
  private static AccountExpiredLaunchProtections launchProtection(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      AccountStartSessionOperatorAuthorizationService startSession)
      throws IOException {
    var owners = new ServiceEndpointsProperties();
    owners.setGameSessionService(
        FirstWalkWorkload.endpoint(GAME_SESSION, FirstWalkPorts.GAME_SESSION_LAUNCH_READ));
    owners.setWorldManagementService(
        FirstWalkWorkload.endpoint(WORLD, FirstWalkPorts.WORLD_LAUNCH));
    var tls = workload.tls();
    var channels = new GrpcChannelFactory();
    var preparations =
        listeners.open(
            new WorldStartSessionExecutionTerminalReadClient(owners, tls, channels, NS),
            WorldStartSessionExecutionTerminalReadClient::init);
    var activations =
        listeners.open(
            new GrpcWorldOriginalStartSessionActivationTerminalReadClient(
                owners, tls, channels, NS),
            GrpcWorldOriginalStartSessionActivationTerminalReadClient::init);
    listeners.add(
        AccountOrdinaryDevLaunchProtectionRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.ACCOUNT_LAUNCH_PROTECTION),
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing(),
            dsl,
            transactions,
            startSession,
            new AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients(
                listeners.open(
                    new CanonicalGameInstanceLaunchAssociationClient(owners, tls, channels, NS),
                    CanonicalGameInstanceLaunchAssociationClient::init),
                listeners.open(
                    new GrpcOriginalStartSessionCurrentAttemptClient(owners, tls, channels, NS),
                    GrpcOriginalStartSessionCurrentAttemptClient::init),
                listeners.open(
                    new GrpcAccountInitialAdmissionSettlementReadClient(owners, tls, channels, NS),
                    GrpcAccountInitialAdmissionSettlementReadClient::init),
                preparations,
                activations)));
    return new AccountExpiredLaunchProtections(dsl, transactions, preparations, activations);
  }

  private static io.grpc.ManagedChannel channel(
      FirstWalkListeners listeners, FirstWalkWorkload workload, String service, int port)
      throws IOException {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                FirstWalkWorkload.endpoint(service, port), port, workload.tls(), true);
    listeners.own(channel::shutdownNow);
    return channel;
  }

  private static RedisScriptContribution contribution(RedisScriptDescriptor descriptor) {
    return new RedisScriptContribution() {
      @Override
      public String ownerId() {
        return descriptor.owner();
      }

      @Override
      public Collection<RedisScriptDescriptor> descriptors() {
        return List.of(descriptor);
      }
    };
  }

  /** Up only while the signer is ACTIVE and every private listener is bound. */
  @Bean
  HealthIndicator firstWalkHealthIndicator(AccountFirstWalkServing serving) {
    return () -> (serving.ready() ? Health.up() : Health.down()).build();
  }
}
