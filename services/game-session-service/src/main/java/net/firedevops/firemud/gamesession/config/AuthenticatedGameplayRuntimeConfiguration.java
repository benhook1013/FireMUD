package net.firedevops.firemud.gamesession.config;

import com.zaxxer.hikari.HikariDataSource;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.BindableService;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.config.InstalledPlayCoordinationTls;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.gamesession.client.AccountClient;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayLoginAccountClient;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorAssignmentClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.InstalledFixtureLookClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
import net.firedevops.firemud.gamesession.repository.DirectTextAuthenticatedLobbyRepository;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.repository.InstalledIssuerCoordinationPublisher;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupSweep;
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
        "firemud.game-session.authenticated-gameplay.enabled",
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
    @SuppressFBWarnings(
        value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
        justification = "The installed fixture pins its actor capability to this read-only mount.")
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
    @SuppressFBWarnings(
        value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
        justification = "The issuer hold uses the exact private mount owned by the Kind installer.")
    InstalledIssuerCoordinationPublisher installedIssuerCoordinationPublisher(
        @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer) {
      return new InstalledIssuerCoordinationPublisher(
          Path.of("/run/firemud-kind-coordination/issuer/coordination.sock"), writer);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(
        name = {
          "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT",
          "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF",
          "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER"
        },
        havingValue = "true")
    InitialAccountSql installedFixtureInitialAccountSql(
        @Value("${FIREMUD_SMOKE_INITIAL_ACCOUNT_POSTGRES_PASSWORD:}") String password) {
      requireFixtureDatabasePassword(password);
      var pool = new HikariDataSource();
      pool.setPoolName("installed-fixture-initial-account");
      pool.setJdbcUrl(FIXTURE_ADMISSION_JDBC_URL);
      pool.setUsername("game_session_fixture_initial_account");
      pool.setPassword(password);
      pool.setMinimumIdle(0);
      pool.setMaximumPoolSize(4);
      pool.setConnectionTimeout(5_000);
      return new InitialAccountSql(pool);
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
        InitialAccountSql sql,
        @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer,
        @Value("${firemud.grpc.workload-namespace:}") String namespace,
        @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId) {
      return new InstalledFixtureInitialAccountBarrier(sql.context(), writer, namespace, runId);
    }

    // FINAL's bounded INITIAL reads require the exact INITIAL role's retireable connection
    // loans. Own this pool privately, never as the application's DataSource.
    static final class InitialAccountSql implements AutoCloseable {
      private final HikariDataSource pool;

      private InitialAccountSql(HikariDataSource pool) {
        this.pool = pool;
      }

      DSLContext context() {
        return DSL.using(pool, SQLDialect.POSTGRES);
      }

      @Override
      public void close() {
        pool.close();
      }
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
          RunOwnedIssuerBootstrap issuers,
          AccountGameplayAdmissionLeaseClient leases,
          @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer,
          @Value("${FIREMUD_SMOKE_ORIGINAL_NEW_POSTGRES_PASSWORD:}") String databasePassword) {
        var sql = fixtureAdmissionSql("game_session_fixture_original_new", databasePassword);
        return new InstalledFixtureOriginalNewCandidate(sql, issuers, leases, writer);
      }
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("installed-play-kind & !prod & !production")
    @ConditionalOnProperty(
        name = {
          "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
          "FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED",
          "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT",
          "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF",
          "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER",
          "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL",
          "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL",
          "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK",
          "firemud.game-session.authenticated-gameplay.enabled"
        },
        havingValue = "true")
    @ConditionalOnProperty(
        name = PreV1GateWaivers.PROPERTY,
        havingValue = "false",
        matchIfMissing = true)
    static class InstalledFinalAdmissionConfiguration {
      @Bean(destroyMethod = "close")
      FinalAdmissionSql installedFixtureFinalAdmissionSql(
          @Value("${FIREMUD_SMOKE_FINAL_ADMISSION_POSTGRES_PASSWORD:}") String password) {
        requireFixtureDatabasePassword(password);
        var pool = new HikariDataSource();
        pool.setPoolName("installed-fixture-final-admission");
        pool.setJdbcUrl(FIXTURE_ADMISSION_JDBC_URL);
        pool.setUsername("game_session_fixture_final_admission");
        pool.setPassword(password);
        pool.setMinimumIdle(0);
        pool.setMaximumPoolSize(4);
        pool.setConnectionTimeout(5_000);
        return new FinalAdmissionSql(pool);
      }

      @Bean(initMethod = "init", destroyMethod = "close")
      AccountTenantCapacityClient installedFixtureTenantCapacityClient(
          ServiceEndpointsProperties endpoints,
          CommonGrpcClientProperties tls,
          GrpcChannelFactory channels,
          @Value("${firemud.grpc.workload-namespace:}") String namespace) {
        if (!"dev".equals(namespace))
          throw new IllegalArgumentException("Installed final admission requires dev");
        return new AccountTenantCapacityClient(
            endpoints, tls, channels, namespace, Clock.systemUTC());
      }

      @Bean(initMethod = "init", destroyMethod = "close")
      CanonicalPreseededActorRuntimeReferenceClient installedFixtureEntityReferenceClient(
          ServiceEndpointsProperties endpoints,
          CommonGrpcClientProperties tls,
          GrpcChannelFactory channels,
          @Value("${firemud.grpc.workload-namespace:}") String namespace) {
        return new CanonicalPreseededActorRuntimeReferenceClient(
            endpoints, tls, channels, namespace);
      }

      @Bean(initMethod = "init", destroyMethod = "close")
      InstalledFixtureLookClient installedFixtureLookClient(
          ServiceEndpointsProperties endpoints,
          CommonGrpcClientProperties tls,
          GrpcChannelFactory channels,
          LookTextRenderer renderer) {
        return new InstalledFixtureLookClient(endpoints, tls, channels, renderer);
      }

      @Bean
      InstalledFixtureFinalAdmission installedFixtureFinalAdmission(
          FinalAdmissionSql sql,
          RunOwnedIssuerBootstrap issuers,
          InstalledFixtureInitialAccountBarrier initial,
          AccountGameplayAdmissionLeaseClient leases,
          AccountTenantCapacityClient capacity,
          AccountPublicJwksCache jwks,
          CanonicalInitialPlayerLocationClient world,
          WorldCanonicalInstanceLifecycleClient lifecycle,
          CanonicalPreseededActorRuntimeReferenceClient entity,
          RuntimeIdentity identity,
          @Qualifier("installedIssuerCoordinationWriter") PinnedRedisClient writer,
          @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
          @Value(
                  "${firemud.game-session.initial-gameplay-login.protected-sources.coordination.uri:}")
              String configuredUri,
          @Value(
                  "${firemud.game-session.initial-gameplay-login.protected-sources.coordination.command-timeout-millis:0}")
              int commandTimeoutMillis) {
        return new InstalledFixtureFinalAdmission(
            sql.context(),
            writer,
            InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
                configuredUri, commandTimeoutMillis),
            issuers,
            initial,
            leases,
            capacity,
            jwks,
            new CanonicalInitialPlayerLocationRegionResolver(
                world, new CanonicalRegionBootstrapAssignmentResolver(lifecycle)),
            entity,
            identity,
            Clock.systemUTC(),
            runId);
      }

      @Bean
      BindableService installedFixtureFinalAdmissionAccountRead(
          InstalledFixtureFinalAdmission owner) {
        return owner.protectedAccountRead();
      }

      // Own this role's retireable pool without exposing it as the application's DataSource.
      static final class FinalAdmissionSql implements AutoCloseable {
        private final HikariDataSource pool;

        private FinalAdmissionSql(HikariDataSource pool) {
          this.pool = pool;
        }

        DSLContext context() {
          return DSL.using(pool, SQLDialect.POSTGRES);
        }

        @Override
        public void close() {
          pool.close();
        }
      }
    }

    private static final String FIXTURE_ADMISSION_JDBC_URL =
        "jdbc:postgresql://postgres:5432/game_session_service?currentSchema=game_session_service"
            + "&connectTimeout=5&loginTimeout=10&socketTimeout=30&options=-c%20statement_timeout%3D20000";

    private static void requireFixtureDatabasePassword(String password) {
      if (!password.matches("[a-f0-9]{64}")) {
        throw new IllegalArgumentException(
            "Installed fixture admission database credentials are unavailable");
      }
    }

    private static DSLContext fixtureAdmissionSql(String role, String password) {
      requireFixtureDatabasePassword(password);
      return DSL.using(
          new DriverManagerDataSource(FIXTURE_ADMISSION_JDBC_URL, role, password),
          SQLDialect.POSTGRES);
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
      var sql = DSL.using(installedIssuerDataSource(databasePassword), SQLDialect.POSTGRES);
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

    static DriverManagerDataSource installedIssuerDataSource(String databasePassword) {
      if (!databasePassword.matches("[a-f0-9]{64}")) {
        throw new IllegalArgumentException("Installed issuer database credentials are unavailable");
      }
      var source =
          new DriverManagerDataSource(
              "jdbc:postgresql://postgres:5432/game_session_service?currentSchema=game_session_service",
              "game_session_fixture_issuer_owner",
              databasePassword);
      // This dedicated source does not inherit ordinary application datasource budgets.
      // Keep each SQL statement shorter than the socket read timeout so a failed attempt
      // can release its Coordination hold and retry with the original fixture identity.
      var properties = new Properties();
      properties.setProperty("connectTimeout", "5");
      properties.setProperty("loginTimeout", "10");
      properties.setProperty("socketTimeout", "30");
      properties.setProperty("options", "-c statement_timeout=20s");
      source.setConnectionProperties(properties);
      return source;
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
  InitialGameplayLoginCleanupSweep initialGameplayLoginCleanupSweep(
      InitialGameplayLoginOwner logins) {
    return new InitialGameplayLoginCleanupSweep(logins::resumeUnfinishedCleanup);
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
