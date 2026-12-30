package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Installed only in the speed test's Spring contexts. The result reader uses its own connection.
 */
final class CommandWork {
  // A worker may be inside a socket read when the scenario cancels it. Keep ownership
  // until it returns. PostgreSQL normally cancels first, even if the client disappears.
  static final int STATEMENT_MS = Math.toIntExact(CommandScenario.NO_PROGRESS.toMillis()) + 1000;
  static final int NETWORK_MS = STATEMENT_MS + 1000;

  // Both contexts in this serial test use the same channel factory configuration.
  private static final AtomicLong CALLS = new AtomicLong();

  static class Channels extends GrpcChannelFactory implements ClientInterceptor {
    @Override
    protected ManagedChannelBuilder<?> createPlaintextBuilder(String target, int port) {
      return super.createPlaintextBuilder(target, port).intercept(this);
    }

    @Override
    public <Q, R> ClientCall<Q, R> interceptCall(
        MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
      CALLS.incrementAndGet();
      return next.newCall(method, options);
    }
  }

  @Bean
  @Primary
  CountingDatabase measuredDatabase(@Qualifier("dataSource") DataSource pool) throws SQLException {
    pool.unwrap(HikariDataSource.class).setConnectionTimeout(2000);
    return new CountingDatabase(pool);
  }

  static final class CountingDatabase extends DelegatingDataSource implements CommandListener {
    private final AtomicLong sql = new AtomicLong();
    private final AtomicLong transactions = new AtomicLong();
    private final AtomicLong redis = new AtomicLong();

    CountingDatabase(DataSource pool) {
      super(pool);
    }

    Map<String, Long> snapshot() {
      return Map.of(
          "sql.game-session",
          sql.get(),
          "transactions",
          transactions.get(),
          "redis",
          redis.get(),
          "grpc",
          CALLS.get());
    }

    /** One autocommit and two statements in one explicit transaction, before measuring. */
    void verifyJdbcCounts() throws SQLException {
      var before = snapshot();
      try (var connection = getConnection();
          var statement = connection.createStatement()) {
        statement.execute("SELECT 1");
        connection.setAutoCommit(false);
        statement.execute("SELECT 2");
        statement.execute("SELECT 3");
        connection.rollback();
      }
      assertEquals(3L, sql.get() - before.get("sql.game-session"));
      assertEquals(2L, transactions.get() - before.get("transactions"));
    }

    @Override
    public void commandStarted(CommandStartedEvent event) {
      redis.incrementAndGet();
    }

    @Override
    public Connection getConnection() throws SQLException {
      return measuredConnection(super.getConnection());
    }

    private Connection measuredConnection(Connection connection) throws SQLException {
      // The caller closes the connection through the proxy once ownership has transferred.
      try {
        connection.setNetworkTimeout(Runnable::run, NETWORK_MS);
        return (Connection)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                  Object result = invoke(connection, method, args);
                  if (result instanceof Statement statement) {
                    return measuredStatement(connection, statement, method.getReturnType());
                  }
                  return result;
                });
      } catch (SQLException | RuntimeException | Error failure) {
        connection.close();
        throw failure;
      }
    }

    // Count a transaction on its first execution, including autocommit and rolled-back work.
    // A JDBC batch is one execution but contains one statement per addBatch.
    private Object measuredStatement(Connection connection, Statement statement, Class<?> type) {
      return Proxy.newProxyInstance(
          getClass().getClassLoader(),
          new Class<?>[] {type},
          new java.lang.reflect.InvocationHandler() {
            private int batchSize;

            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
              String name = method.getName();
              if (name.equals("addBatch")) {
                batchSize++;
              } else if (name.equals("clearBatch")) {
                batchSize = 0;
              } else if (name.startsWith("execute")) {
                int count = name.endsWith("Batch") ? batchSize : 1;
                if (name.endsWith("Batch")) {
                  batchSize = 0;
                }
                sql.addAndGet(count);
                if (count > 0
                    && (connection.getAutoCommit()
                        || connection.unwrap(BaseConnection.class).getTransactionState()
                            == TransactionState.IDLE)) {
                  transactions.incrementAndGet();
                }
              }
              return CommandWork.invoke(statement, method, args);
            }
          });
    }
  }

  private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getCause();
    }
  }
}
