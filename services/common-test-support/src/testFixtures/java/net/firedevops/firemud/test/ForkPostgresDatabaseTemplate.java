package net.firedevops.firemud.test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Consumer;
import org.testcontainers.containers.PostgreSQLContainer;

/** A lazily migrated PostgreSQL image shared by test classes in the current JVM. */
public final class ForkPostgresDatabaseTemplate {
  private final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());
  private final Consumer<ConnectionSettings> migrate;
  private Database template;

  public ForkPostgresDatabaseTemplate(Consumer<ConnectionSettings> migrate) {
    this.migrate = migrate;
  }

  public synchronized void prepare() {
    if (template != null) return;

    try {
      postgres.start();
      PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(postgres);
      var source = createDatabase(null);
      migrate.accept(source.connectionSettings());
      source.requireIdentity();
      execute("ALTER DATABASE " + source.name + " ALLOW_CONNECTIONS false");
      Runtime.getRuntime()
          .addShutdownHook(new Thread(postgres::stop, "fork-postgres-template-shutdown"));
      template = source;
    } catch (RuntimeException | Error failure) {
      try {
        postgres.stop();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  public synchronized Database checkout() {
    prepare();
    template.requireIdentity();
    return createDatabase(template.name);
  }

  private Database createDatabase(String source) {
    String name = "test_clone_" + UUID.randomUUID().toString().replace("-", "");
    execute("CREATE DATABASE " + name + (source == null ? "" : " TEMPLATE " + source));
    return new Database(name, requireOid(name));
  }

  private ConnectionSettings admin() {
    return new ConnectionSettings(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private void execute(String sql) {
    try (var owner = admin().connect();
        var statement = owner.createStatement()) {
      statement.execute(sql);
    } catch (SQLException failure) {
      throw new IllegalStateException("PostgreSQL template operation failed: " + sql, failure);
    }
  }

  private long requireOid(String name) {
    try (var owner = admin().connect();
        var statement = owner.prepareStatement("SELECT oid FROM pg_database WHERE datname = ?")) {
      statement.setString(1, name);
      try (var result = statement.executeQuery()) {
        if (result.next()) return result.getLong(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read test database identity: " + name, failure);
    }
    throw new IllegalStateException("Test database is missing: " + name);
  }

  public record ConnectionSettings(String url, String username, String password) {
    private Connection connect() throws SQLException {
      return DriverManager.getConnection(
          url + (url.contains("?") ? "&" : "?") + "connectTimeout=10&socketTimeout=60",
          username,
          password);
    }
  }

  /** A caller-owned database. Close connections and pools before releasing it. */
  public final class Database implements AutoCloseable {
    private final String name;
    private final long oid;
    private boolean closed;

    private Database(String name, long oid) {
      this.name = name;
      this.oid = oid;
    }

    private synchronized void requireIdentity() {
      if (closed || requireOid(name) != oid) {
        throw new IllegalStateException("Test PostgreSQL database identity changed: " + name);
      }
    }

    public ConnectionSettings connectionSettings() {
      requireIdentity();
      var admin = admin();
      int query = admin.url().indexOf('?');
      int end = query < 0 ? admin.url().length() : query;
      int start = admin.url().lastIndexOf('/', end - 1) + 1;
      return new ConnectionSettings(
          admin.url().substring(0, start) + name + admin.url().substring(end),
          admin.username(),
          admin.password());
    }

    @Override
    public synchronized void close() {
      if (!closed) {
        requireIdentity();
        // An interrupted JDBC connection can leave a backend running after its pool closes.
        // The generated name and verified OID identify only this test's private database.
        execute("DROP DATABASE " + name + " WITH (FORCE)");
        closed = true;
      }
    }
  }
}
