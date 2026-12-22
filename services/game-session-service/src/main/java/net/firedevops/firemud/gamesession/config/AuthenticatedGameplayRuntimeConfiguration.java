package net.firedevops.firemud.gamesession.config;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.config.InstalledPlayCoordinationTls;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.gamesession.client.AccountClient;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayLoginAccountClient;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorAssignmentClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog;
import net.firedevops.firemud.gamesession.repository.DirectTextAuthenticatedLobbyRepository;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository;
import net.firedevops.firemud.gamesession.repository.InstalledIssuerCoordinationPublisher;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginContextRedisClient;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCoordinationQualification;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisAttemptClosure;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.InstalledFixtureActorPlacement;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

/** Default-off receiving composition; every protected authority must be independently supplied. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "firemud.game-session.authenticated-gameplay",
    name = "enabled",
    havingValue = "true")
public class AuthenticatedGameplayRuntimeConfiguration {
  @Configuration(proxyBeanMethods = false)
  @Profile("installed-play-kind & !prod & !production")
  @ConditionalOnProperty(
      name = {
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
        "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT"
      },
      havingValue = "true")
  @ConditionalOnProperty(
      name = PreV1GateWaivers.PROPERTY,
      havingValue = "false",
      matchIfMissing = true)
  static class InstalledFixturePlacementConfiguration {
    @Bean(initMethod = "init", destroyMethod = "close")
    CanonicalPreseededActorAssignmentClient installedFixtureEntityAssignment(
        ServiceEndpointsProperties endpoints,
        CommonGrpcClientProperties tls,
        GrpcChannelFactory channels,
        @Value("${firemud.grpc.workload-namespace:}") String namespace) {
      return new CanonicalPreseededActorAssignmentClient(endpoints, tls, channels, namespace);
    }

    @Bean(initMethod = "init", destroyMethod = "close")
    CanonicalInitialPlayerLocationClient installedFixtureWorldPlacement(
        ServiceEndpointsProperties endpoints,
        CommonGrpcClientProperties tls,
        GrpcChannelFactory channels,
        @Value("${firemud.grpc.workload-namespace:}") String namespace) {
      return new CanonicalInitialPlayerLocationClient(endpoints, tls, channels, namespace);
    }

    @Bean
    InstalledFixtureActorPlacement installedFixtureActorPlacement(
        CanonicalPreseededActorAssignmentClient entity,
        CanonicalInitialPlayerLocationClient world,
        WorldCanonicalInstanceLifecycleClient lifecycle,
        @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId) {
      return new InstalledFixtureActorPlacement(
          Path.of("/firemud-owner-fixture-actor/capability.json"),
          runId,
          entity,
          world,
          new CanonicalInitialPlayerLocationRegionResolver(
              world, new CanonicalRegionBootstrapAssignmentResolver(lifecycle)));
    }

    @Bean(initMethod = "init", destroyMethod = "close")
    @ConditionalOnProperty(
        name = "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF",
        havingValue = "true")
    AccountPlayerAdmissionEntitlementClient installedPlayerAdmissionEntitlement(
        ServiceEndpointsProperties endpoints,
        CommonGrpcClientProperties tls,
        GrpcChannelFactory channels,
        @Value("${firemud.grpc.workload-namespace:}") String namespace) {
      return new AccountPlayerAdmissionEntitlementClient(
          endpoints, tls, channels, namespace, Clock.systemUTC());
    }
  }

  @Configuration(proxyBeanMethods = false)
  @Profile("installed-play-kind & !prod & !production")
  @ConditionalOnProperty(
      name = {
        "firemud.game-session.authenticated-gameplay.enabled",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
        "FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED"
      },
      havingValue = "true")
  @ConditionalOnProperty(
      name = PreV1GateWaivers.PROPERTY,
      havingValue = "false",
      matchIfMissing = true)
  static class InstalledIssuerBootstrapConfiguration {
    @Bean(initMethod = "init", destroyMethod = "close")
    AccountIssuerAuthoritySourceClient installedIssuerAuthoritySourceClient(
        ServiceEndpointsProperties endpoints,
        CommonGrpcClientProperties tls,
        GrpcChannelFactory channels,
        @Value("${firemud.grpc.workload-namespace:}") String namespace) {
      return new AccountIssuerAuthoritySourceClient(endpoints, tls, channels, namespace);
    }

    @Bean(destroyMethod = "shutdown")
    PinnedRedisClient installedIssuerCoordinationWriter(
        @Value("${firemud.game-session.initial-gameplay-login.protected-sources.coordination.uri:}")
            String configuredUri,
        @Value(
                "${firemud.game-session.initial-gameplay-login.protected-sources.coordination.command-timeout-millis:0}")
            int commandTimeoutMillis,
        @Value(
                "${firemud.game-session.initial-gameplay-login.protected-sources.coordination.installed-ca-pem-base64:}")
            String installedCaPemBase64,
        @Value(
                "${firemud.game-session.initial-gameplay-login.protected-sources.coordination.installed-ca-sha256:}")
            String installedCaSha256,
        Environment environment) {
      var uri =
          InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
              configuredUri, commandTimeoutMillis);
      var options =
          InstalledPlayCoordinationTls.options(
                  uri, environment, installedCaPemBase64, installedCaSha256)
              .orElseThrow();
      return PinnedRedisClient.create(uri, options);
    }

    @Bean
    InstalledIssuerCoordinationPublisher installedIssuerCoordinationPublisher(
        @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer) {
      return new InstalledIssuerCoordinationPublisher(
          Path.of("/run/firemud-kind-coordination/issuer/coordination.sock"), writer);
    }

    @Bean
    @ConditionalOnProperty(
        name = {
          "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT",
          "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF",
          "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER"
        },
        havingValue = "true")
    InstalledFixtureInitialAccountBarrier installedFixtureInitialAccountBarrier(
        DSLContext dsl,
        @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer,
        @Value("${firemud.grpc.workload-namespace:}") String namespace,
        @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId) {
      return new InstalledFixtureInitialAccountBarrier(dsl, writer, namespace, runId);
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("installed-play-kind & !prod & !production")
    @ConditionalOnProperty(
        name = {
          "firemud.game-session.authenticated-gameplay.enabled",
          "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
          "FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED",
          "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT",
          "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF",
          "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER",
          "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL"
        },
        havingValue = "true")
    @ConditionalOnProperty(
        name = PreV1GateWaivers.PROPERTY,
        havingValue = "false",
        matchIfMissing = true)
    static class InstalledOriginalNewConfiguration {
      @Bean(initMethod = "init", destroyMethod = "close")
      AccountGameplayAdmissionLeaseClient installedFixtureAdmissionLeaseClient(
          ServiceEndpointsProperties endpoints,
          CommonGrpcClientProperties tls,
          GrpcChannelFactory channels,
          @Value("${firemud.grpc.workload-namespace:}") String namespace) {
        return new AccountGameplayAdmissionLeaseClient(endpoints, tls, channels, namespace);
      }

      @Bean
      InstalledFixtureOriginalNewCandidate installedFixtureOriginalNewCandidate(
          DSLContext dsl,
          RunOwnedIssuerBootstrap issuers,
          AccountGameplayAdmissionLeaseClient leases,
          @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer) {
        return new InstalledFixtureOriginalNewCandidate(dsl, issuers, leases, writer);
      }
    }

    @Bean
    RunOwnedIssuerBootstrap installedIssuerBootstrap(
        AccountIssuerAuthoritySourceClient account,
        InstalledIssuerCoordinationPublisher coordination,
        @Value("${FIREMUD_SMOKE_ISSUER_POSTGRES_PASSWORD:}") String databasePassword,
        @Value("${firemud.grpc.workload-namespace:}") String namespace,
        @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capabilityPath,
        @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256:}") String capabilityDigest,
        @Value("${FIREMUD_SMOKE_ISSUER_LAYOUT_PATH:}") String layoutPath,
        @Value("${FIREMUD_SMOKE_ISSUER_LAYOUT_SHA256:}") String layoutDigest,
        @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
        @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String project) {
      if (!databasePassword.matches("[a-f0-9]{64}")) {
        throw new IllegalArgumentException("Installed issuer database credentials are unavailable");
      }
      var source =
          new DriverManagerDataSource(
              "jdbc:postgresql://postgres:5432/game_session_service?currentSchema=game_session_service",
              "game_session_fixture_issuer_owner",
              databasePassword);
      var sql = DSL.using(source, SQLDialect.POSTGRES);
      return new RunOwnedIssuerBootstrap(
          sql,
          account,
          () -> coordination,
          Path.of(capabilityPath),
          capabilityDigest,
          Path.of(layoutPath),
          layoutDigest,
          namespace,
          runId,
          project);
    }
  }

  @Bean(initMethod = "initialize", destroyMethod = "close")
  CanonicalGameplayLoginAccountClient canonicalGameplayLoginAccountClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      BlockingGrpcStubCustomizer customizer,
      AccountAsymmetricJwtVerifier verifier,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new CanonicalGameplayLoginAccountClient(
        endpoints,
        tls,
        channels,
        customizer,
        namespace,
        Clock.systemUTC(),
        Duration.ofSeconds(3),
        verifier);
  }

  @Bean
  InitialGameplayLoginOwner initialGameplayLoginOwner(
      InitialGameplayLoginRedisBinding binding,
      InitialGameplayLoginCoordinationQualification qualification,
      CanonicalGameplayLoginAccountClient account,
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    var contexts =
        new InitialGameplayLoginContextRedisClient(
            binding,
            RedisScriptCatalog.fromContributions(
                List.of(new InitialGameplayLoginRedisScriptContribution())),
            qualification);
    var cleanup =
        new InitialGameplayLoginCleanupOwner(
            new InitialGameplayLoginCoordinationJournalRepository(dsl),
            new InitialGameplayLoginRedisAttemptClosure(contexts),
            account,
            transactions);
    return new InitialGameplayLoginOwner(contexts, cleanup, account);
  }

  @Bean
  DirectTextWorldSelectionService authenticatedDirectTextWorldSelections(
      GameplayWorldCatalog catalog, CanonicalPlayerRouteReadService routes) {
    return new DirectTextWorldSelectionService(catalog, routes, Clock.systemUTC());
  }

  @Bean
  DirectTextAuthenticatedLobbyOwner directTextAuthenticatedLobbyOwner(
      DSLContext dsl,
      DirectTextWorldSelectionService selections,
      AccountClient account,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new DirectTextAuthenticatedLobbyOwner(
        new DirectTextAuthenticatedLobbyRepository(dsl),
        selections,
        account,
        transactions,
        Clock.systemUTC());
  }
}
