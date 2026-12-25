package net.firedevops.firemud.entitymanagement.runtimecatalog;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.BindableService;
import io.grpc.ServerInterceptors;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.runtimecatalog.FixedDemoCatalogObserver;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.entitymanagement.config.PreseededActorAssignmentConfiguration;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository.CatalogConflictException;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentService;
import net.firedevops.firemud.entitymanagement.service.RunOwnedPreseededActorAssignmentAuthorityAdapter;
import net.firedevops.firemud.entitymanagement.service.impl.RunOwnedFixtureLookEntityGrpcService;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs the installed catalog and immutable actor reads without starting Entity writers. */
public final class InstalledFixedDemoEntityObserver {
  private InstalledFixedDemoEntityObserver() {}

  public static void main(String[] args) throws Exception {
    FixedDemoCatalogObserver.serveEntity(InstalledFixedDemoEntityObserver::bind);
  }

  private static List<BindableService> bind(
      FixedDemoCatalogObserver.Installation installation, String activeTrustRootFingerprint) {
    var source =
        readPool(
            installation.jdbcUrl(),
            installation.login(),
            installation.readPassword(),
            installation.schema());
    var transactions = new DataSourceTransactionManager(source);
    var transactionalSource = new TransactionAwareDataSourceProxy(source);
    var sql = DSL.using(transactionalSource, SQLDialect.POSTGRES);
    var coverage =
        new FixedDemoEntitySqlCoverage(
            sql,
            new FixedDemoEntitySqlCoverage.Installation(
                installation.namespace(),
                installation.database(),
                installation.databaseId(),
                installation.schema(),
                installation.schemaId(),
                installation.schemaOwnerId(),
                installation.login(),
                installation.loginId(),
                installation.relationIds()));
    var repository =
        new EntityRuntimeFamilyCatalogRepository(
            sql, transactions, installation.schema(), installation.namespace());
    // Complete the read-only owner setup before advertising the gRPC listener.
    observe(coverage, new Request(installation.catalogRequestId(), installation.namespace()));
    var catalogs =
        new EntityRuntimeFamilyCatalogReadGrpcService(
            request -> {
              if (!installation.catalogRequestId().equals(request.readRequestId())) {
                throw new CatalogConflictException(
                    "Installer-pinned Entity catalog request required");
              }
              var before = observe(coverage, request);
              var evidence = repository.read(request);
              if (!before.equals(observe(coverage, request))) {
                throw new CatalogConflictException("Installed Entity roster observation changed");
              }
              return evidence;
            },
            installation.namespace());
    var reads = new TransactionTemplate(transactions);
    reads.setReadOnly(true);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    var characters =
        new CharacterRepository(
            DSL.using(
                transactionalSource, SQLDialect.POSTGRES, new Settings().withRenderSchema(false)));
    var receipts = new PreseededActorAssignmentReceiptService(characters, reads);
    var factory = new PreseededActorAssignmentConfiguration();
    var actorService =
        activeTrustRootFingerprint == null
            ? factory.bindRunOwnedPreseededActorReads(
                installation.namespace(), characters, receipts)
            : fixtureActorWriter(installation, factory, receipts, activeTrustRootFingerprint);
    if (!"true".equals(System.getenv("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK"))) {
      return List.of(catalogs, actorService);
    }
    if (!"false".equals(System.getenv("FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED"))) {
      throw new IllegalStateException("Installed Entity LOOK requires waivers disabled");
    }
    var look =
        RunOwnedFixtureLookEntityGrpcService.installed(
            sql,
            transactions,
            installation.namespace(),
            requiredEnvironment("FIREMUD_SMOKE_RUN_ID"),
            requiredEnvironment("FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH"),
            requiredEnvironment("FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH"),
            requiredEnvironment("FIREMUD_SMOKE_GAME_LOGIC_LEAF_SHA256"),
            receipts);
    return List.of(catalogs, actorService, look);
  }

  /**
   * Keeps the read login's connections between reads. A connection that breaks fails its read, and
   * an unused one is dropped within about 40 seconds, because the pool looks every 30. The writer
   * login stays unpooled: cleanup closes that login and waits for its last session to end.
   */
  static HikariDataSource readPool(String jdbcUrl, String login, String password, String schema) {
    var pool = new HikariDataSource();
    pool.setPoolName("installed-fixture-entity-reads");
    pool.setJdbcUrl(jdbcUrl);
    pool.setUsername(login);
    pool.setPassword(password);
    pool.setSchema(schema);
    pool.setMinimumIdle(0);
    pool.setMaximumPoolSize(4);
    pool.setIdleTimeout(10_000);
    pool.setConnectionTimeout(5_000);
    return pool;
  }

  private static BindableService fixtureActorWriter(
      FixedDemoCatalogObserver.Installation installation,
      PreseededActorAssignmentConfiguration factory,
      PreseededActorAssignmentReceiptService receipts,
      String activeTrustRootFingerprint) {
    String login = requiredEnvironment("FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_LOGIN");
    if (!"dev".equals(installation.namespace())
        || !"entity_fixture_actor_writer".equals(login)
        || login.equals(installation.login())) {
      throw new IllegalStateException("Installed Entity actor writer requires its isolated role");
    }
    var writerSource = new DriverManagerDataSource(installation.jdbcUrl(), login, writerPassword());
    writerSource.setSchema(installation.schema());
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(writerSource));
    var characters =
        new CharacterRepository(
            DSL.using(
                new TransactionAwareDataSourceProxy(writerSource),
                SQLDialect.POSTGRES,
                new Settings().withRenderSchema(false)));

    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(requiredEnvironment("FIREMUD_SERVICES_ACCOUNT_SERVICE"));
    endpoints.setGameSessionService(requiredEnvironment("FIREMUD_SERVICES_GAME_SESSION_SERVICE"));
    var tls = new CommonGrpcClientProperties();
    tls.setCaCert(requiredEnvironment("FIREMUD_GRPC_CA_CERT_PATH"));
    tls.setCertChain(requiredEnvironment("FIREMUD_GRPC_CERT_CHAIN_PATH"));
    tls.setPrivateKey(requiredEnvironment("FIREMUD_GRPC_PRIVATE_KEY_PATH"));
    var channels = new GrpcChannelFactory();
    String namespace = installation.namespace();
    var identity = factory.preseededActorAccountIdentityClient(endpoints, tls, channels, namespace);
    var staging =
        factory.preseededActorStagingEligibilityClient(endpoints, tls, channels, namespace);
    var gameSession =
        factory.preseededActorAssignmentOwnerReadClient(endpoints, tls, channels, namespace);
    try {
      identity.init();
      staging.init();
      gameSession.init();
    } catch (IOException unavailable) {
      throw new IllegalStateException(
          "Installed Entity assignment owner clients unavailable", unavailable);
    }
    var capability =
        RunOwnedPreseededActorAssignmentAuthorityAdapter.forInstalledFixture(
            requiredEnvironment("FIREMUD_SMOKE_PRESEEDED_ACTOR_ASSIGNMENT_CAPABILITY_PATH"),
            installation.runId(),
            namespace,
            activeTrustRootFingerprint);
    var service =
        new PreseededActorAssignmentService(
            capability,
            factory.enabledPreseededActorAccountIdentityPort(identity),
            factory.enabledPreseededActorStagingEligibilityPort(staging),
            factory.preseededActorAssignmentOwnerEvidencePort(gameSession, namespace),
            characters,
            transactions);
    var handler =
        factory.canonicalPreseededActorAssignmentGrpcService(namespace, service, receipts);
    return () ->
        ServerInterceptors.intercept(
            handler, factory.canonicalPreseededActorAssignmentPeerInterceptor(namespace));
  }

  private static String writerPassword() {
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            Path.of(requiredEnvironment("FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_PASSWORD_PATH")),
            128,
            () -> new IllegalStateException("Installed Entity writer credential unavailable"));
    try {
      String password = new String(bytes, StandardCharsets.US_ASCII);
      if (!password.matches("[a-zA-Z0-9_-]{32,128}")) {
        throw new IllegalStateException("Installed Entity writer credential unavailable");
      }
      return password;
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  private static String requiredEnvironment(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("Installed Entity writer input unavailable: " + name);
    }
    return value;
  }

  private static FixedDemoEntitySqlCoverage.Evidence observe(
      FixedDemoEntitySqlCoverage coverage, Request request) {
    try {
      return coverage.observe(request);
    } catch (IllegalStateException refused) {
      throw new CatalogConflictException("Installed Entity roster observation refused");
    }
  }
}
