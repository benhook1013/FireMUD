package integration.net.firedevops.firemud.accountservice.repository;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.function.Executable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/** Test-only PostgreSQL fixture backed by a disposable Testcontainers database. */
public final class AccountPostgresIntegrationFixture {
  public static final String FORK_CURRENT_SCHEMA = "gameplay_admission_current_template";

  /**
   * Typed Account issuance fixture composition using the actual DataSource transaction manager.
   * This honors MANDATORY owner writes and standalone REQUIRES_NEW read-only proof reads; it does
   * not wrap signers, Redis operations or protected-workload authentication in a SQL transaction.
   */
  public static AccountGameplayDelegationIssuanceRepository transactionalIssuanceOwner(
      AccountGameplayDelegationIssuanceRepository target, PlatformTransactionManager manager) {
    TransactionInterceptor transactions = new TransactionInterceptor();
    transactions.setTransactionManager(manager);
    transactions.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
    ProxyFactory owner = new ProxyFactory(target);
    owner.setProxyTargetClass(true);
    owner.addAdvice(transactions);
    return (AccountGameplayDelegationIssuanceRepository)
        owner.getProxy(AccountGameplayDelegationIssuanceRepository.class.getClassLoader());
  }

  private final PostgreSQLContainer<?> container;
  private final boolean requireDurablePrimary;
  private boolean started;

  public AccountPostgresIntegrationFixture() {
    this(false);
  }

  public AccountPostgresIntegrationFixture(boolean requireDurablePrimary) {
    this.requireDurablePrimary = requireDurablePrimary;
    PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestContainerImages.postgres());
    if (requireDurablePrimary) {
      postgres = postgres.withCommand(durablePostgresCommand());
    }
    container = postgres;
  }

  public void start() {
    assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is unavailable; the PostgreSQL test fixture requires Testcontainers");
    container.start();
    started = true;
    try {
      PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(container);
      if (requireDurablePrimary) {
        verifyDurablePrimary();
      }
    } catch (RuntimeException startupFailure) {
      stop();
      throw startupFailure;
    }
  }

  public void stop() {
    if (started) {
      container.stop();
      started = false;
    }
  }

  public DriverManagerDataSource dataSource() {
    return dataSource(null);
  }

  public DriverManagerDataSource dataSource(String schema) {
    return dataSource(null, schema);
  }

  private DriverManagerDataSource dataSource(String database, String schema) {
    if (!started) {
      throw new IllegalStateException("The PostgreSQL test fixture has not started");
    }
    String url = container.getJdbcUrl();
    if (database != null) {
      int queryStart = url.indexOf('?');
      int databaseEnd = queryStart < 0 ? url.length() : queryStart;
      int databaseStart = url.lastIndexOf('/', databaseEnd - 1) + 1;
      url = url.substring(0, databaseStart) + database + url.substring(databaseEnd);
    }
    String username = container.getUsername();
    String password = container.getPassword();
    if (schema != null) {
      if (!schema.matches("[a-z][a-z0-9_]{0,62}")) {
        throw new IllegalArgumentException("Generated test PostgreSQL schema name is invalid");
      }
      url += (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setUrl(url);
    dataSource.setUsername(username);
    dataSource.setPassword(password);
    Properties connectionProperties = new Properties();
    connectionProperties.setProperty("connectTimeout", "10");
    connectionProperties.setProperty("socketTimeout", "60");
    dataSource.setConnectionProperties(connectionProperties);
    return dataSource;
  }

  /** Creates a disposable database in this fixture's Testcontainers instance. */
  public OwnedDatabase createDatabase() {
    return createDatabase(null);
  }

  private OwnedDatabase createDatabase(String template) {
    String name = "account_fixture_" + UUID.randomUUID().toString().replace("-", "");
    var admin = new JdbcTemplate(dataSource());
    admin.execute("CREATE DATABASE " + name + (template == null ? "" : " TEMPLATE " + template));
    return new OwnedDatabase(name, Objects.requireNonNull(databaseOid(name)));
  }

  private Long databaseOid(String name) {
    return new JdbcTemplate(dataSource())
        .queryForObject(
            "SELECT (SELECT oid::bigint FROM pg_database WHERE datname = ?)", Long.class, name);
  }

  static void requireDatabaseIdentity(String name, long expected, Long actual) {
    if (!Objects.equals(expected, actual)) {
      throw new IllegalStateException("Test PostgreSQL database identity changed: " + name);
    }
  }

  /** A fixture-owned database that may be frozen as an immutable clone source. */
  public final class OwnedDatabase implements AutoCloseable {
    private final String name;
    private final long oid;
    private boolean sealed;
    private boolean closed;

    private OwnedDatabase(String name, long oid) {
      this.name = name;
      this.oid = oid;
    }

    public DriverManagerDataSource dataSource(String schema) {
      if (sealed || closed) throw new IllegalStateException("Fixture database is not writable");
      var source = AccountPostgresIntegrationFixture.this.dataSource(name, schema);
      requireDatabaseIdentity(
          name,
          oid,
          new JdbcTemplate(source)
              .queryForObject(
                  "SELECT oid::bigint FROM pg_database WHERE datname = current_database()",
                  Long.class));
      return source;
    }

    public boolean exists() {
      return databaseOid(name) != null;
    }

    public void sealAsTemplate() {
      if (sealed || closed) throw new IllegalStateException("Fixture database is not writable");
      requireDatabaseIdentity(name, oid, databaseOid(name));
      new JdbcTemplate(AccountPostgresIntegrationFixture.this.dataSource())
          .execute("ALTER DATABASE " + name + " ALLOW_CONNECTIONS false");
      sealed = true;
    }

    public OwnedDatabase cloneDatabase() {
      if (!sealed || closed) throw new IllegalStateException("Fixture template is unavailable");
      requireDatabaseIdentity(name, oid, databaseOid(name));
      return createDatabase(name);
    }

    @Override
    public void close() {
      if (!closed) {
        requireDatabaseIdentity(name, oid, databaseOid(name));
        new JdbcTemplate(AccountPostgresIntegrationFixture.this.dataSource())
            .execute("DROP DATABASE " + name);
        closed = true;
      }
    }
  }

  /** Prepares the fork's durable PostgreSQL and the sealed, current Account migration image. */
  public static List<Map<String, Object>> prepareForkCurrentTemplate() {
    return ForkCurrentAccountDatabase.prepare();
  }

  /** Checks out a private, migrated database. The caller owns its close. */
  public static OwnedDatabase checkoutForkCurrentDatabase() {
    return ForkCurrentAccountDatabase.checkout();
  }

  /** Registers private, freshly migrated databases for automatic cleanup after each test case. */
  public static final class ForkDatabaseCases implements AfterEachCallback {
    private final List<OwnedDatabase> databases = new ArrayList<>();

    public DriverManagerDataSource checkout() {
      return track(checkoutForkCurrentDatabase(), FORK_CURRENT_SCHEMA);
    }

    /** Registers a separately created database for the same per-case cleanup. */
    public DriverManagerDataSource track(OwnedDatabase database, String schema) {
      databases.add(database);
      return database.dataSource(schema);
    }

    @Override
    public void afterEach(ExtensionContext context) {
      try {
        assertAll(databases.reversed().stream().map(database -> (Executable) database::close));
      } finally {
        databases.clear();
      }
    }
  }

  public static List<Map<String, Object>> migrationHistory(DriverManagerDataSource dataSource) {
    return new JdbcTemplate(dataSource)
            .queryForList(
                "SELECT installed_rank, version, script, checksum, success"
                    + " FROM flyway_schema_history ORDER BY installed_rank")
            .stream()
            .map(Collections::unmodifiableMap)
            .toList();
  }

  private static final class ForkCurrentAccountDatabase {
    private static final AccountPostgresIntegrationFixture POSTGRES =
        new AccountPostgresIntegrationFixture(true);
    private static OwnedDatabase template;
    private static List<Map<String, Object>> history;

    private static synchronized List<Map<String, Object>> prepare() {
      if (template != null) return history;

      POSTGRES.start();
      try {
        var database = POSTGRES.createDatabase();
        var source = database.dataSource(FORK_CURRENT_SCHEMA);
        Flyway.configure()
            .dataSource(source)
            .schemas(FORK_CURRENT_SCHEMA)
            .defaultSchema(FORK_CURRENT_SCHEMA)
            .placeholders(Map.of("serviceSchema", FORK_CURRENT_SCHEMA))
            .locations("classpath:db/migration")
            .load()
            .migrate();
        var migrated = migrationHistory(source);
        if (migrated.isEmpty())
          throw new IllegalStateException("Account template was not migrated");
        database.sealAsTemplate();
        Runtime.getRuntime()
            .addShutdownHook(new Thread(POSTGRES::stop, "account-fork-postgres-shutdown"));
        history = migrated;
        template = database;
        return history;
      } catch (RuntimeException | Error failure) {
        try {
          POSTGRES.stop();
        } catch (RuntimeException | Error cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    private static synchronized OwnedDatabase checkout() {
      prepare();
      return template.cloneDatabase();
    }
  }

  /** Reads and validates the live PostgreSQL settings required by durable commit confirmation. */
  public DurablePrimarySettings verifyDurablePrimary() {
    DurablePrimarySettings settings =
        new JdbcTemplate(dataSource())
            .queryForObject(
                "SELECT pg_is_in_recovery(), current_setting('fsync'), "
                    + "current_setting('synchronous_commit')",
                (result, rowNumber) ->
                    new DurablePrimarySettings(
                        result.getBoolean(1), result.getString(2), result.getString(3)));
    if (settings == null) {
      throw new IllegalStateException("Durable PostgreSQL primary settings are unavailable");
    }
    validateDurablePrimarySettings(
        settings.inRecovery(), settings.fsync(), settings.synchronousCommit());
    return settings;
  }

  static String[] durablePostgresCommand() {
    return new String[] {"postgres", "-c", "fsync=on", "-c", "synchronous_commit=on"};
  }

  static void validateDurablePrimarySettings(
      boolean inRecovery, String fsync, String synchronousCommit) {
    if (inRecovery || !"on".equals(fsync) || !"on".equals(synchronousCommit)) {
      throw new IllegalStateException(
          "Durable PostgreSQL primary required (pg_is_in_recovery=false, fsync=on, "
              + "synchronous_commit=on); observed pg_is_in_recovery="
              + inRecovery
              + ", fsync="
              + fsync
              + ", synchronous_commit="
              + synchronousCommit);
    }
  }

  public record DurablePrimarySettings(
      boolean inRecovery, String fsync, String synchronousCommit) {}
}
