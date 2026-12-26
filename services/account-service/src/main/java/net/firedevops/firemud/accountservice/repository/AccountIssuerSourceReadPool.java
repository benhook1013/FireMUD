package net.firedevops.firemud.accountservice.repository;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/**
 * Private connection lifetime for the two issuer reads. Never a candidate for Flyway or other
 * owners.
 */
public final class AccountIssuerSourceReadPool implements AutoCloseable {
  private final HikariDataSource pool;

  public AccountIssuerSourceReadPool(DataSource account) throws SQLException {
    var main = account.unwrap(HikariDataSource.class);
    var config = new HikariConfig();
    config.setPoolName("account-issuer-source-read");
    config.setJdbcUrl(main.getJdbcUrl());
    config.setSchema(main.getSchema());
    config.setCredentials(main.getCredentials());
    config.setDataSourceProperties(main.getDataSourceProperties());
    config.setMaximumPoolSize(AccountIssuerSourceSnapshotReadOwner.MAX_READS);
    config.setMinimumIdle(0);
    config.setInitializationFailTimeout(-1);
    config.setConnectionTimeout(
        TimeUnit.SECONDS.toMillis(AccountIssuerSourceSnapshotReadOwner.MAX_READ_SECONDS));
    config.setValidationTimeout(1_000);
    config.addDataSourceProperty("connectTimeout", "3");
    // pgjdbc holds the connection lock while its separate cancel socket waits for EOF.
    // Bound both connect and read on that socket independently of the data socket.
    config.addDataSourceProperty("cancelSignalTimeout", "1");
    // PostgreSQL owns the transaction deadline. Bound a silent socket even during commit or
    // rollback, without changing the deadline on a borrowed connection or closing it early.
    config.addDataSourceProperty(
        "socketTimeout",
        Integer.toString(AccountIssuerSourceSnapshotReadOwner.MAX_READ_SECONDS + 1));
    pool = new HikariDataSource(config);
  }

  public AccountIssuerSourceSnapshotReadOwner owner(String namespace) {
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES);
    var sources =
        new AccountAuthoritySourceEvidenceRepository(
            dsl,
            new AccountAuthorityGenerationRepository(dsl),
            new AccountAuthorityOutboxRepository(dsl));
    return new AccountIssuerSourceSnapshotReadOwner(
        sources, dsl, new DataSourceTransactionManager(pool), namespace);
  }

  @Override
  public void close() {
    pool.close();
  }
}
