package net.firedevops.firemud.recovery.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.test.util.ReflectionTestUtils;

@ResourceLock("postgresql-driver-protocol-logger")
class RecoveryJournalHealthIndicatorTest {
  private static final long CALLER_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(2);
  private static final long PROBE_WATCHDOG_SECONDS = 5;
  private static final Logger DRIVER_PROTOCOL_LOGGER =
      Logger.getLogger("org.postgresql.core.v3.QueryExecutorImpl");
  private Level previousDriverProtocolLoggerLevel;

  @BeforeEach
  void setDriverProtocolLoggerBaseline() {
    previousDriverProtocolLoggerLevel = DRIVER_PROTOCOL_LOGGER.getLevel();
    DRIVER_PROTOCOL_LOGGER.setLevel(Level.INFO);
  }

  @AfterEach
  void restoreDriverProtocolLoggerLevel() {
    DRIVER_PROTOCOL_LOGGER.setLevel(previousDriverProtocolLoggerLevel);
  }

  @ParameterizedTest
  @CsvSource({"0,1600,false", "5000,1600,true", "750,750,false"})
  void readinessBoundsTheProbeAndRestoresTheBorrowedConnection(
      int originalTimeout, int expectedTimeout, boolean queryFails) throws SQLException {
    DataSource source = mock(DataSource.class);
    try (Connection connection = mock(Connection.class);
        PreparedStatement canonicalDeparse = mock(PreparedStatement.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class)) {
      String canonicalSql = "SET LOCAL quote_all_identifiers = 'off'";
      var monotonicNanos = new AtomicLong();
      when(source.getConnection())
          .thenAnswer(ignored -> {
            monotonicNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(400));
            return connection;
          });
      when(connection.getAutoCommit()).thenReturn(true);
      when(connection.getNetworkTimeout()).thenReturn(originalTimeout);
      when(connection.prepareStatement(anyString())).thenReturn(statement);
      when(connection.prepareStatement(canonicalSql)).thenReturn(canonicalDeparse);
      if (queryFails) {
        when(statement.executeQuery()).thenThrow(new SQLException("fixture database unavailable"));
      } else {
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getBoolean(1)).thenReturn(true);
      }

      var indicator =
          new RecoveryJournalHealthIndicator(source, CALLER_DEADLINE_NANOS, monotonicNanos::get);
      try {
        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(queryFails ? Status.DOWN : Status.UP);
        var sequence = inOrder(connection, canonicalDeparse, statement, rows);
        sequence.verify(connection).setNetworkTimeout(any(), eq(expectedTimeout));
        sequence.verify(connection).setAutoCommit(false);
        assertThat(sequence.verify(connection).prepareStatement(canonicalSql)).isNull();
        assertThat(sequence.verify(canonicalDeparse).execute()).isFalse();
        assertThat(
                sequence
                    .verify(connection)
                    .prepareStatement(argThat(sql -> sql.contains("SELECT"))))
            .isNull();
        sequence.verify(statement).setQueryTimeout(2);
        assertThat(sequence.verify(statement).executeQuery()).isNull();
        if (queryFails) {
          sequence.verify(statement).close();
          sequence.verify(canonicalDeparse).close();
          sequence.verify(connection).rollback();
        } else {
          sequence.verify(rows).close();
          sequence.verify(statement).close();
          sequence.verify(connection).commit();
          sequence.verify(canonicalDeparse).close();
        }
        sequence.verify(connection).setAutoCommit(true);
        sequence.verify(connection).setNetworkTimeout(any(), eq(originalTimeout));
        sequence.verify(connection).close();
      } finally {
        indicator.stopProbes();
        rows.close();
        statement.close();
        canonicalDeparse.close();
        connection.close();
      }
    }
  }

  @Test
  void readinessTimesOutWhileBorrowingAndDoesNotQueueASecondBorrow() throws Exception {
    DataSource source = mock(DataSource.class);
    var acquiring = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var borrowFinished = new CountDownLatch(1);
    var connectionClosed = new CountDownLatch(1);
    try (Connection connection = mock(Connection.class)) {
      doAnswer(
              ignored -> {
                connectionClosed.countDown();
                return null;
              })
          .when(connection)
          .close();
      when(source.getConnection())
          .thenAnswer(ignored -> {
            acquiring.countDown();
            try {
              release.await();
            } finally {
              borrowFinished.countDown();
            }
            return connection;
          });

      var deadlines = new ControlledProbeDeadline();
      var indicator = deadlines.indicator(source);
      try {
        deadlines.assertTimesOutWhileBlocked(indicator, acquiring);
        assertThat(borrowFinished.getCount()).isEqualTo(1);
        deadlines.assertTimesOutWhileBlocked(indicator, acquiring);
        var probes = (ThreadPoolExecutor) ReflectionTestUtils.getField(indicator, "probes");
        assertThat(probes).isNotNull();
        assertThat(probes.getTaskCount()).isEqualTo(1);
        assertThat(verify(source, times(1)).getConnection()).isNull();
        release.countDown();
        assertThat(connectionClosed.await(5, TimeUnit.SECONDS)).isTrue();
        verify(connection).close();
      } finally {
        release.countDown();
        indicator.stopProbes();
      }
    }
  }

  @Test
  void overlappingHealthCallersAwaitOneSuccessfulProbe() throws Exception {
    DataSource source = mock(DataSource.class);
    try (Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class)) {
      when(source.getConnection()).thenReturn(connection);
      when(connection.getAutoCommit()).thenReturn(true);
      when(connection.prepareStatement(anyString())).thenReturn(statement);
      var queryStarted = new CountDownLatch(1);
      var releaseQuery = new CountDownLatch(1);
      when(statement.executeQuery())
          .thenAnswer(ignored -> {
            queryStarted.countDown();
            releaseQuery.await();
            return rows;
          });
      when(rows.next()).thenReturn(true);
      when(rows.getBoolean(1)).thenReturn(true);

      var indicator = new RecoveryJournalHealthIndicator(source, TimeUnit.SECONDS.toNanos(15));
      try {
        var first = new FutureTask<>(indicator::health);
        Thread.ofVirtual().start(first);
        assertThat(queryStarted.await(5, TimeUnit.SECONDS)).isTrue();

        var second = new FutureTask<>(indicator::health);
        Thread secondThread = Thread.ofVirtual().unstarted(second);
        secondThread.start();
        awaitTimedWaiting(secondThread);
        assertThat(verify(source, times(1)).getConnection()).isNull();

        releaseQuery.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(Status.UP);
        assertThat(second.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(Status.UP);
        assertThat(verify(source, times(1)).getConnection()).isNull();
      } finally {
        releaseQuery.countDown();
        indicator.stopProbes();
        rows.close();
        statement.close();
        connection.close();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void readinessChecksDriverTracingAgainAfterSuccessfulProbe(boolean enableTracingDuringProbe)
      throws Exception {
    DataSource source = mock(DataSource.class);
    try (Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class)) {
      Level prior = DRIVER_PROTOCOL_LOGGER.getLevel();
      var enableTracing = new AtomicBoolean(enableTracingDuringProbe);
      var tracingLock = new Object();
      when(source.getConnection()).thenReturn(connection);
      when(connection.getAutoCommit()).thenReturn(true);
      when(connection.prepareStatement(anyString())).thenReturn(statement);
      when(statement.executeQuery()).thenReturn(rows);
      when(rows.next()).thenReturn(true);
      when(rows.getBoolean(1))
          .thenAnswer(ignored -> {
            synchronized (tracingLock) {
              if (enableTracing.get()) {
                DRIVER_PROTOCOL_LOGGER.setLevel(Level.FINEST);
              }
            }
            return true;
          });

      var indicator =
          new RecoveryJournalHealthIndicator(
              source, CALLER_DEADLINE_NANOS, () -> 0L, (probe, unusedDeadline) -> probe.get());
      try {
        synchronized (tracingLock) {
          DRIVER_PROTOCOL_LOGGER.setLevel(Level.INFO);
        }
        assertThat(boundedHealth(indicator).getStatus())
            .isEqualTo(enableTracingDuringProbe ? Status.DOWN : Status.UP);
        verify(connection).close();
      } finally {
        synchronized (tracingLock) {
          enableTracing.set(false);
          DRIVER_PROTOCOL_LOGGER.setLevel(prior);
        }
        indicator.stopProbes();
        rows.close();
        statement.close();
        connection.close();
      }
    }
  }

  @Test
  void readinessRetainsBorrowThroughDelayedCleanupThenAcceptsFreshProbe() throws Exception {
    DataSource source = mock(DataSource.class);
    try (Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class)) {
      when(source.getConnection()).thenReturn(connection);
      when(connection.getAutoCommit()).thenReturn(true);
      when(connection.prepareStatement(anyString())).thenReturn(statement);
      when(statement.executeQuery()).thenReturn(rows);
      when(rows.next()).thenReturn(true);
      when(rows.getBoolean(1)).thenReturn(true);

      var closing = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var closeFinished = new CountDownLatch(1);
      doAnswer(
              ignored -> {
                closing.countDown();
                release.await();
                closeFinished.countDown();
                return null;
              })
          .doNothing()
          .when(connection)
          .close();

      var deadlines = new ControlledProbeDeadline();
      var indicator = deadlines.indicator(source);
      try {
        deadlines.assertTimesOutWhileBlocked(indicator, closing);
        assertThat(closeFinished.getCount()).isEqualTo(1);
        // close() is still blocked. The successful readiness row must have been read first.
        verify(rows).getBoolean(1);
        deadlines.assertTimesOutWhileBlocked(indicator, closing);
        var probes = (ThreadPoolExecutor) ReflectionTestUtils.getField(indicator, "probes");
        assertThat(probes).isNotNull();
        assertThat(probes.getTaskCount()).isEqualTo(1);
        assertThat(verify(source, times(1)).getConnection()).isNull();

        release.countDown();
        assertThat(closeFinished.await(5, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (probes.getCompletedTaskCount() == 0 && System.nanoTime() < deadline) {
          Thread.sleep(10);
        }
        assertThat(probes.getCompletedTaskCount()).isEqualTo(1);
        assertThat(boundedHealth(indicator).getStatus()).isEqualTo(Status.UP);
        assertThat(verify(source, times(2)).getConnection()).isNull();
      } finally {
        release.countDown();
        indicator.stopProbes();
        rows.close();
        statement.close();
        connection.close();
      }
    }
  }

  private static final class ControlledProbeDeadline {
    private record Wait(long budgetNanos, CompletableFuture<Boolean> expiry) {}

    private final AtomicLong clock = new AtomicLong();
    private final LinkedBlockingQueue<Wait> waits = new LinkedBlockingQueue<>();

    private RecoveryJournalHealthIndicator indicator(DataSource source) {
      return new RecoveryJournalHealthIndicator(
          source, CALLER_DEADLINE_NANOS, clock::get, this::await);
    }

    private boolean await(CompletableFuture<Boolean> probe, long budgetNanos)
        throws InterruptedException, ExecutionException, TimeoutException {
      var expiry = new CompletableFuture<Boolean>();
      waits.add(new Wait(budgetNanos, expiry));
      try {
        return Boolean.TRUE.equals(
            CompletableFuture.anyOf(probe, expiry).get(PROBE_WATCHDOG_SECONDS, TimeUnit.SECONDS));
      } catch (ExecutionException failed) {
        if (failed.getCause() instanceof TimeoutException timeout) {
          throw timeout;
        }
        throw failed;
      }
    }

    private void assertTimesOutWhileBlocked(
        RecoveryJournalHealthIndicator indicator, CountDownLatch blocked) throws Exception {
      var result = new FutureTask<>(indicator::health);
      Thread.ofVirtual().start(result);
      assertThat(blocked.await(PROBE_WATCHDOG_SECONDS, TimeUnit.SECONDS)).isTrue();
      Wait wait = waits.poll(PROBE_WATCHDOG_SECONDS, TimeUnit.SECONDS);
      assertThat(wait).isNotNull();
      assertThat(wait.budgetNanos()).isEqualTo(CALLER_DEADLINE_NANOS);
      assertThat(result.isDone()).isFalse();
      clock.addAndGet(wait.budgetNanos());
      wait.expiry().completeExceptionally(new TimeoutException("controlled caller deadline"));
      assertThat(result.get(PROBE_WATCHDOG_SECONDS, TimeUnit.SECONDS).getStatus())
          .isEqualTo(Status.DOWN);
    }
  }

  private static Health boundedHealth(RecoveryJournalHealthIndicator indicator) throws Exception {
    var result = new FutureTask<>(indicator::health);
    Thread.ofVirtual().start(result);
    return result.get(5, TimeUnit.SECONDS);
  }

  private static void awaitTimedWaiting(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (thread.isAlive()
        && thread.getState() != Thread.State.TIMED_WAITING
        && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
  }
}
