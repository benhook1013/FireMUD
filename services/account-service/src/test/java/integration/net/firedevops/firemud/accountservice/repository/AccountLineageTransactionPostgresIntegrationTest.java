package net.firedevops.firemud.accountservice.repository;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.zaxxer.hikari.HikariDataSource;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Context;
import io.grpc.Deadline;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class AccountLineageTransactionPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  @Test
  void aLaterQueryInOneSourceStageCannotKeepTheEarlierLockForAnotherBudget() throws SQLException {
    try (var reader = POSTGRES.dataSource().getConnection();
        var blocker = POSTGRES.dataSource().getConnection()) {
      reader.setAutoCommit(false);
      blocker.setAutoCommit(false);
      var source = DSL.using(reader, SQLDialect.POSTGRES);
      var other = DSL.using(blocker, SQLDialect.POSTGRES);
      other.fetch("SELECT pg_advisory_xact_lock(2)");
      source.execute("SET LOCAL transaction_timeout = '10s'");
      source.fetch("SELECT pg_advisory_xact_lock(1)");
      assertThat(other.fetchSingle("SELECT pg_try_advisory_xact_lock(1)").get(0, Boolean.class))
          .isFalse();

      AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
          source, Deadline.after(2, TimeUnit.SECONDS));
      source.fetch("SELECT pg_sleep(0.5)");
      // A per-statement limit alone cancels the second statement (57014). The transaction
      // limit instead ends the transaction (25P04), releasing its first lock without our help.
      assertThatThrownBy(() -> source.fetch("SELECT pg_advisory_xact_lock(2)"))
          .isInstanceOfSatisfying(
              DataAccessException.class, ex -> assertThat(ex.sqlState()).isEqualTo("25P04"));
      assertThat(other.fetchSingle("SELECT pg_try_advisory_xact_lock(1)").get(0, Boolean.class))
          .isTrue();
      blocker.rollback();
    }
  }

  @Test
  void theLineageBudgetNeverExtendsStricterDatabaseTimeouts() throws SQLException {
    try (var reader = POSTGRES.dataSource().getConnection()) {
      reader.setAutoCommit(false);
      var source = DSL.using(reader, SQLDialect.POSTGRES);
      source.execute("SET LOCAL transaction_timeout = '1500ms'");
      source.execute("SET LOCAL statement_timeout = '750ms'");
      AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
          source, Deadline.after(2, TimeUnit.SECONDS));
      assertThat(source.fetchSingle("SHOW transaction_timeout").get(0, String.class))
          .isEqualTo("1500ms");
      assertThat(source.fetchSingle("SHOW statement_timeout").get(0, String.class))
          .isEqualTo("750ms");
      reader.rollback();
    }
  }

  private enum Stop {
    CANCELLATION,
    CALLER_DEADLINE,
    OWNER_LIMIT
  }

  @ParameterizedTest
  @EnumSource(Stop.class)
  void lineageReadLeavesThePoolQueueWhileTheOnlyConnectionIsStillHeld(Stop stop) throws Exception {
    try (var pool = new HikariDataSource();
        var reader = Executors.newSingleThreadExecutor();
        var timer = Executors.newSingleThreadScheduledExecutor()) {
      pool.setDataSource(POSTGRES.dataSource());
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(0);
      pool.setConnectionTimeout(10_000);
      var registry = mock(AccountGameplayDelegationTokenRegistry.class);
      var owner =
          new AccountOriginalNewBoundGameplayCredentialOwner(
              pool,
              "test",
              mock(AccountGameplayAdmissionCallerVerifier.class),
              mock(AccountGameplayDelegationSigner.class),
              registry,
              mock(AccountResponseEnvelopeCryptography.class),
              Clock.systemUTC());
      var lineage =
          new OriginalNewLineage(
              UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
      var peer =
          GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service")
              .orElseThrow();
      var authenticated = Context.ROOT.withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
      try (var held = pool.getConnection();
          var caller =
              stop == Stop.CALLER_DEADLINE
                  ? authenticated.withDeadlineAfter(900, MILLISECONDS, timer)
                  : authenticated.withCancellation()) {
        var stats = pool.getHikariPoolMXBean();
        long started = System.nanoTime();
        var read = reader.submit(caller.wrap(() -> owner.requireActiveLineage(lineage)));
        await("lineage read waiting for the only connection")
            .pollInterval(10, MILLISECONDS)
            .atMost(1_500, MILLISECONDS)
            .until(() -> stats.getThreadsAwaitingConnection() == 1);
        if (stop == Stop.CANCELLATION) {
          assertThat(read.isDone()).isFalse();
          started = System.nanoTime();
          caller.cancel(null);
        }

        // Returning an error alone could leave a worker waiting for Hikari's ten-second timeout.
        long limit =
            switch (stop) {
              case CANCELLATION -> 1_000;
              case CALLER_DEADLINE -> 1_700;
              case OWNER_LIMIT -> 3_500;
            };
        await("caller and database borrower both finished")
            .pollInterval(10, MILLISECONDS)
            .atMost(limit, MILLISECONDS)
            .until(() -> read.isDone() && stats.getThreadsAwaitingConnection() == 0);
        long elapsed = NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isLessThan(limit);
        if (stop == Stop.CALLER_DEADLINE) assertThat(elapsed).isGreaterThanOrEqualTo(700);
        if (stop == Stop.OWNER_LIMIT) assertThat(elapsed).isGreaterThanOrEqualTo(1_800);
        assertThatThrownBy(read::get)
            .isInstanceOf(ExecutionException.class)
            .cause()
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
        assertThat(held.isClosed()).isFalse();
        assertThat(stats.getActiveConnections()).isOne();
        verifyNoInteractions(registry);
      }
    }
  }

  @Test
  void stalledLineageRepliesReleaseAllFourSlotsWithoutUnblockingThoseSockets() throws Exception {
    try (var database = POSTGRES.createDatabase()) {
      var source = database.dataSource(null);
      // This fixture exercises transport/transaction ownership, not admission migration or
      // minting authority. The actual owner SELECT sees a deliberately empty private table.
      try (var connection = source.getConnection()) {
        DSL.using(connection, SQLDialect.POSTGRES)
            .execute(
                "CREATE TABLE account_original_new_bound_gameplay_issuances (lease_id uuid PRIMARY KEY)");
      }
      try (var pool = new HikariDataSource();
          var proxy = new LineageReplyBlackhole(source);
          var callers = Executors.newVirtualThreadPerTaskExecutor();
          var timer = Executors.newSingleThreadScheduledExecutor()) {
        pool.setDataSource(proxy.source());
        pool.setMaximumPoolSize(4);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(10_000);

        // Establish every real startup exchange and return the four connections to Hikari.
        // Hikari may create a separate startup probe; select actual lineage SQL sockets below.
        var borrowed = new ArrayList<java.sql.Connection>();
        try {
          for (int i = 0; i < 4; i++) borrowed.add(pool.getConnection());
        } finally {
          for (var connection : borrowed) connection.close();
        }
        int beforeReads = proxy.accepted.get();
        assertThat(beforeReads).isGreaterThanOrEqualTo(4);
        var registry = mock(AccountGameplayDelegationTokenRegistry.class);
        var owner =
            new AccountOriginalNewBoundGameplayCredentialOwner(
                pool,
                "test",
                mock(AccountGameplayAdmissionCallerVerifier.class),
                mock(AccountGameplayDelegationSigner.class),
                registry,
                mock(AccountResponseEnvelopeCryptography.class),
                Clock.systemUTC());
        var lineage =
            new OriginalNewLineage(
                UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
        var peer =
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service")
                .orElseThrow();
        var authenticated = Context.ROOT.withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);

        var ready = new CountDownLatch(4);
        var start = new CountDownLatch(1);
        var reads = new ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < 4; i++) {
          reads.add(
              callers.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                try (var context = authenticated.withDeadlineAfter(1_500, MILLISECONDS, timer)) {
                  context.run(() -> owner.requireActiveLineage(lineage));
                }
                return null;
              }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        assertThat(proxy.blocked.await(2, TimeUnit.SECONDS))
            .as("four actual stopWithCaller SQL requests reached the blackhole")
            .isTrue();
        for (var read : reads) {
          assertThatThrownBy(() -> read.get(4, TimeUnit.SECONDS))
              .isInstanceOf(ExecutionException.class)
              .cause()
              .isExactlyInstanceOf(IllegalStateException.class)
              .hasMessage("Original-new bound gameplay credential is unavailable");
        }
        // The test never releases, answers or closes those four blackholed sockets.
        // Physical cleanup must come from the bounded real JDBC operations themselves.
        assertThat(proxy.disconnected.await(8, TimeUnit.SECONDS))
            .as("all four blackholed client transports closed without a server reply")
            .isTrue();
        var stats = pool.getHikariPoolMXBean();
        await("timed-out physical borrowers returned")
            .pollInterval(10, MILLISECONDS)
            .atMost(8, TimeUnit.SECONDS)
            .until(() -> stats.getActiveConnections() == 0);
        await("fifth real lineage read can reach the database after bounded cleanup")
            .pollInterval(50, MILLISECONDS)
            .atMost(8, TimeUnit.SECONDS)
            .untilAsserted(() -> {
              try (var context = authenticated.withDeadlineAfter(2, TimeUnit.SECONDS, timer)) {
                assertThatThrownBy(() -> context.run(() -> owner.requireActiveLineage(lineage)))
                    .isExactlyInstanceOf(
                        AccountOriginalNewBoundGameplayCredentialOwner.LineageNotActiveException
                            .class);
              }
            });
        assertThat(proxy.accepted.get()).isGreaterThan(beforeReads);
        assertThat(proxy.healthyAuthorityReads.get()).isPositive();
        assertThat(proxy.lateAuthorityReads.get()).isZero();
        assertThat(proxy.failure.get()).isNull();
        verifyNoInteractions(registry);
        // A healthy pooled connection retains its ordinary configured transport budget.
        try (var healthy = pool.getConnection()) {
          assertThat(healthy.getNetworkTimeout()).isEqualTo(60_000);
          assertThat(DSL.using(healthy, SQLDialect.POSTGRES).fetchValue("SELECT 1")).isEqualTo(1);
        }
      }
    }
  }

  /** Local test-only PostgreSQL wire relay; no external service or response is synthesized. */
  private static final class LineageReplyBlackhole implements AutoCloseable {
    private static final String BUDGET_QUERY = "FROM pg_settings CROSS JOIN";
    private static final String LINEAGE_QUERY = "account_original_new_bound_gameplay_issuances";

    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentLinkedQueue<Socket> sockets = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicInteger accepted = new AtomicInteger();
    private final AtomicInteger budgetSockets = new AtomicInteger();
    private final CountDownLatch blocked = new CountDownLatch(4);
    private final CountDownLatch disconnected = new CountDownLatch(4);
    private final Thread acceptor;
    private final AtomicInteger lateAuthorityReads = new AtomicInteger();
    private final AtomicInteger healthyAuthorityReads = new AtomicInteger();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final DriverManagerDataSource source;

    private LineageReplyBlackhole(DriverManagerDataSource upstream) throws IOException {
      URI target =
          URI.create(Objects.requireNonNull(upstream.getUrl()).substring("jdbc:".length()));
      listener = new ServerSocket();
      listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
      source = new DriverManagerDataSource();
      source.setUrl(
          "jdbc:postgresql://127.0.0.1:"
              + listener.getLocalPort()
              + target.getRawPath()
              + "?sslmode=disable");
      source.setUsername(upstream.getUsername());
      source.setPassword(upstream.getPassword());
      var properties = new Properties();
      properties.setProperty("connectTimeout", "10");
      properties.setProperty("socketTimeout", "60");
      source.setConnectionProperties(properties);
      acceptor =
          Thread.ofVirtual()
              .start(() -> {
                while (!closing.get()) {
                  try {
                    Socket client = listener.accept();
                    sockets.add(client);
                    var server = new Socket();
                    sockets.add(server);
                    server.connect(
                        new InetSocketAddress(target.getHost(), target.getPort()), 5_000);
                    client.setTcpNoDelay(true);
                    server.setTcpNoDelay(true);
                    accepted.incrementAndGet();
                    var dropReplies = new AtomicBoolean();
                    var finished = new AtomicBoolean();
                    workers.submit(() -> forwardRequests(client, server, dropReplies, finished));
                    workers.submit(() -> forwardReplies(server, client, dropReplies, finished));
                  } catch (IOException error) {
                    if (!closing.get()) failure.compareAndSet(null, error);
                  }
                }
              });
    }

    private DriverManagerDataSource source() {
      return source;
    }

    private void forwardRequests(
        Socket client, Socket server, AtomicBoolean dropReplies, AtomicBoolean finished) {
      try {
        var input = client.getInputStream();
        var output = server.getOutputStream();
        byte[] bytes = new byte[8192];
        String tail = "";
        boolean sawBudget = false;
        for (int n; (n = input.read(bytes)) >= 0; ) {
          String seen = tail + new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
          if (!sawBudget && seen.contains(BUDGET_QUERY)) {
            sawBudget = true;
            if (budgetSockets.incrementAndGet() <= 4) {
              dropReplies.set(true);
              blocked.countDown();
            }
          }
          if (seen.contains(LINEAGE_QUERY)) {
            if (dropReplies.get()) lateAuthorityReads.incrementAndGet();
            else healthyAuthorityReads.incrementAndGet();
          }
          // Preserve enough preceding bytes for markers split across a TCP read.
          tail = seen.substring(Math.max(0, seen.length() - 64));
          output.write(bytes, 0, n);
          output.flush();
        }
      } catch (IOException error) {
        if (!closing.get() && !dropReplies.get() && !finished.get())
          failure.compareAndSet(null, error);
      } finally {
        finished.set(true);
        // The test retains the old blackholed upstream socket even after driver disconnect.
        if (dropReplies.get()) disconnected.countDown();
        else closeSocket(server);
      }
    }

    private void forwardReplies(
        Socket server, Socket client, AtomicBoolean dropReplies, AtomicBoolean finished) {
      try {
        var input = server.getInputStream();
        var output = client.getOutputStream();
        byte[] bytes = new byte[8192];
        for (int n; (n = input.read(bytes)) >= 0; ) {
          if (!dropReplies.get()) {
            output.write(bytes, 0, n);
            output.flush();
          }
        }
      } catch (IOException error) {
        if (!closing.get() && !dropReplies.get() && !finished.get())
          failure.compareAndSet(null, error);
      } finally {
        finished.set(true);
        if (!dropReplies.get()) closeSocket(client);
      }
    }

    private static void closeSocket(Socket socket) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // Already closed.
      }
    }

    @Override
    public void close() throws Exception {
      closing.set(true);
      listener.close();
      try {
        assertThat(acceptor.join(Duration.ofSeconds(6))).isTrue();
      } finally {
        for (Socket socket : sockets) closeSocket(socket);
        workers.close();
      }
    }
  }
}
