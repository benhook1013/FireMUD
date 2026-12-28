package integration.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.account.v1.AccountIssuerAuthoritySourceSnapshot;
import net.firedevops.firemud.account.v1.ReadCurrentIssuerAuthoritySourceRequest;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException;
import net.firedevops.firemud.accountservice.repository.AccountIssuerSourceReadPool;
import net.firedevops.firemud.accountservice.repository.AccountIssuerSourceSnapshotReadOwner;
import net.firedevops.firemud.accountservice.service.impl.AccountIssuerAuthoritySourceGrpcService;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Physical PostgreSQL proof for current issuer reads, exact retry fences and writer concurrency.
 */
class AccountIssuerSourceSnapshotReadPostgresIntegrationTest {
  private static final String ISSUER = AccountIssuerSourceSnapshotEvidence.ISSUER_ID;
  private static final String NAMESPACE = "test";
  private static final String CALLER = "spiffe://firemud/ns/test/sa/game-session-service";
  private static final String SCHEMA_PREFIX = "account_issuer_read";
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void configurePostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopOwnedContainer() {
    POSTGRES.stop();
  }

  @Test
  void readsOldestRetainedIssuerEventWithLaterHeadAndPreservesIssuerRows() {
    TestContext context = newTestContext();
    var transaction = context.transaction();
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    initializeCanonicalIssuer(context);

    String oldestId = "oldest-issuer-change";
    transaction.executeWithoutResult(status ->
        context.sources().appendIssuerAuthorityChange(ISSUER, "SIGNER_COMPROMISE", oldestId));
    var original =
        Objects.requireNonNull(
            transaction.execute(
                status -> context.sources().readCurrentCanonicalIssuerSource(ISSUER)));
    var oldest = original.latestEvent().orElseThrow();
    assertThat(oldest.outboxSequence()).isEqualTo(1L);
    assertThat(oldest.eventId()).isEqualTo(oldestId);

    String laterId = "later-issuer-change";
    transaction.executeWithoutResult(status ->
        context.sources().appendIssuerAuthorityChange(ISSUER, "ISSUER_SECURITY_CHANGE", laterId));
    var head =
        Objects.requireNonNull(
            transaction.execute(
                status -> context.sources().readCurrentCanonicalIssuerSource(ISSUER)));
    var latest = head.latestEvent().orElseThrow();
    assertThat(latest.outboxSequence()).isEqualTo(2L);
    assertThat(latest.eventId()).isEqualTo(laterId);
    List<String> before = context.issuerRowImages();

    var readback =
        Objects.requireNonNull(
            transaction.execute(status ->
                context
                    .sources()
                    .readExactCanonicalIssuerEvent(ISSUER, 1L, oldestId, oldest.eventDigest())));
    assertThat(readback.currentSnapshot()).isEqualTo(head);
    assertThat(readback.selectedEvent().outboxSequence()).isEqualTo("1");
    assertThat(readback.selectedEvent().issuerAuthGeneration()).isEqualTo("2");
    assertThat(readback.selectedEvent().eventId()).isEqualTo(oldestId);
    assertThat(readback.selectedEvent().eventDigest()).isEqualTo(oldest.eventDigest());
    assertThat(readback.selectedEvent().canonicalJsonUtf8()).isEqualTo(oldest.payload());

    assertThatThrownBy(() ->
            transaction.execute(status ->
                context
                    .sources()
                    .readExactCanonicalIssuerEvent(ISSUER, 1L, laterId, oldest.eventDigest())))
        .isInstanceOf(SourceEvidenceUnavailableException.class);
    assertThatThrownBy(() ->
            transaction.execute(status ->
                context
                    .sources()
                    .readExactCanonicalIssuerEvent(ISSUER, 1L, oldestId, latest.eventDigest())))
        .isInstanceOf(SourceEvidenceUnavailableException.class);
    for (long unavailableSequence : new long[] {0L, 3L}) {
      assertThatThrownBy(() ->
              transaction.execute(status ->
                  context
                      .sources()
                      .readExactCanonicalIssuerEvent(
                          ISSUER, unavailableSequence, oldestId, oldest.eventDigest())))
          .isInstanceOf(SourceEvidenceUnavailableException.class);
    }
    assertThat(context.issuerRowImages()).isEqualTo(before);
  }

  @Test
  void genuineEnrollmentAdvancedEventAndWholeSnapshotRetryAreReadWithoutMutation()
      throws Exception {
    TestContext context = newTestContext();
    initializeCanonicalIssuer(context);
    UUID operation = UUID.randomUUID();
    var baseline = withPeer(() -> context.owner().read(request(operation)));

    assertThat(baseline.evidence().issuerAuthGeneration()).isEqualTo("1");
    assertThat(baseline.evidence().sourceVersion()).isEqualTo("1");
    assertThat(baseline.evidence().lastCommittedOutboxSequence()).isEqualTo("0");
    assertThat(baseline.evidence().sourceEvent()).isEmpty();
    assertThat(baseline.evidence().callerWorkload()).isEqualTo(CALLER);
    assertThat(context.sourceHead()).containsEntry("current_generation", 1L);

    var exactInitialRetry =
        withPeer(() -> context.owner().read(request(operation, Optional.of(baseline.evidence()))));
    assertThat(exactInitialRetry.evidence()).isEqualTo(baseline.evidence());

    String mutationRequestId = "historical-issuer-change-" + UUID.randomUUID();
    context
        .transaction()
        .executeWithoutResult(status ->
            context
                .sources()
                .appendIssuerAuthorityChange(ISSUER, "SIGNER_COMPROMISE", mutationRequestId));

    Map<String, Object> beforeStaleRetry = context.sourceHead();
    var advanced = withPeer(() -> context.owner().read(request(UUID.randomUUID())));
    assertThat(advanced.evidence().issuerAuthGeneration()).isEqualTo("2");
    assertThat(advanced.evidence().sourceVersion()).isEqualTo("2");
    assertThat(advanced.evidence().lastCommittedOutboxSequence()).isEqualTo("1");
    assertThat(advanced.evidence().sourceEvent()).isPresent();
    var event =
        (AccountAuthoritySourceEventV1Codec.IssuerEvent)
            AccountAuthoritySourceEventV1Codec.verify(
                advanced.evidence().sourceEvent().orElseThrow());
    assertThat(event.eventId()).isEqualTo(mutationRequestId);
    assertThat(event.requestId()).isEqualTo(mutationRequestId);
    assertThat(event.eventId())
        .isNotEqualTo(advanced.evidence().reconciliationOperationId().toString());
    assertThat(event.issuerId()).isEqualTo(ISSUER);
    assertThat(event.outboxStreamKey()).isEqualTo(advanced.evidence().outboxStreamKey());
    assertThat(event.outboxSequence()).isEqualTo(advanced.evidence().lastCommittedOutboxSequence());
    assertThat(event.issuerAuthGeneration()).isEqualTo(advanced.evidence().issuerAuthGeneration());
    assertThat(event.sourceVersion()).isEqualTo(advanced.evidence().sourceVersion());

    assertStatus(
        Status.Code.FAILED_PRECONDITION,
        () ->
            withPeer(
                () -> context.owner().read(request(operation, Optional.of(baseline.evidence())))));
    assertThat(context.sourceHead()).isEqualTo(beforeStaleRetry);

    var exactAdvancedRetry =
        withPeer(() ->
            context
                .owner()
                .read(
                    request(
                        advanced.evidence().reconciliationOperationId(),
                        Optional.of(advanced.evidence()))));
    assertThat(exactAdvancedRetry.evidence()).isEqualTo(advanced.evidence());
    assertThat(context.sourceHead()).isEqualTo(beforeStaleRetry);
  }

  @Test
  void missingAndUnsupportedIssuerReadsDenyWithoutEnrollmentOrOutboxMutation() throws Exception {
    TestContext context = newTestContext();
    Map<String, Object> before = context.allIssuerRows();

    assertStatus(
        Status.Code.FAILED_PRECONDITION,
        () -> withPeer(() -> context.owner().read(request(UUID.randomUUID()))));

    // In-process adapter proof with a synthetic same-namespace peer; this does not exercise live
    // mTLS.
    var unsupportedObserver = new RecordingObserver();
    var adapter = new AccountIssuerAuthoritySourceGrpcService(context.owner());
    withPeer(() -> {
      adapter.readCurrentIssuerAuthoritySource(
          request(UUID.randomUUID(), "unsupported-issuer", Optional.empty()), unsupportedObserver);
      return null;
    });

    assertThat(unsupportedObserver.error.getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(unsupportedObserver.error.getDescription())
        .isEqualTo("Malformed Account issuer source request");
    assertThat(unsupportedObserver.observedValue).isFalse();
    assertThat(unsupportedObserver.completed).isFalse();

    assertThat(context.allIssuerRows()).isEqualTo(before);
    assertThat(context.allIssuerRows()).containsEntry("generation_rows", 0L);
    assertThat(context.allIssuerRows()).containsEntry("source_rows", 0L);
    assertThat(context.allIssuerRows()).containsEntry("stream_rows", 0L);
    assertThat(context.allIssuerRows()).containsEntry("event_rows", 0L);
  }

  @Test
  void serializableSnapshotWaitsForIssuerAdvanceAndExactRetryCannotSilentlyRefresh()
      throws Exception {
    TestContext context = newTestContext();
    initializeCanonicalIssuer(context);
    UUID operation = UUID.randomUUID();
    var original = withPeer(() -> context.owner().read(request(operation)));

    CountDownLatch writerLocked = new CountDownLatch(1);
    CountDownLatch writerAppended = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);
    CountDownLatch readerStarted = new CountDownLatch(1);
    var writerPid = new java.util.concurrent.CompletableFuture<Integer>();
    var readerPid = new java.util.concurrent.CompletableFuture<Integer>();
    ExecutorService executor = Executors.newFixedThreadPool(2);
    String mutationRequestId = "concurrent-issuer-change-" + UUID.randomUUID();
    Future<?> writer =
        executor.submit(() ->
            context
                .transaction()
                .executeWithoutResult(status -> {
                  var writerBackendPidRow =
                      Objects.requireNonNull(
                          context.dsl().fetchOne("SELECT pg_backend_pid()"),
                          "Writer backend PID query returned no row");
                  writerPid.complete(
                      Objects.requireNonNull(
                          writerBackendPidRow.get(0, Integer.class),
                          "Writer backend PID query returned NULL"));
                  var locked =
                      context
                          .dsl()
                          .fetchOne(
                              "SELECT generation FROM account_authority_generations "
                                  + "WHERE scope_kind = 'ISSUER' AND issuer_id = ? FOR UPDATE",
                              ISSUER);
                  assertThat(locked).isNotNull();
                  writerLocked.countDown();
                  context
                      .sources()
                      .appendIssuerAuthorityChange(ISSUER, "SIGNER_COMPROMISE", mutationRequestId);
                  writerAppended.countDown();
                  await(releaseWriter, "Issuer writer was not released to commit");
                }));
    Future<AccountIssuerSourceSnapshotReadOwner.ReadResult> reader =
        executor.submit(() -> {
          await(writerAppended, "Issuer writer did not append the source event");
          readerStarted.countDown();
          context.sources().captureNextReadBackendPid(readerPid);
          return withPeer(
              () -> context.owner().read(request(operation, Optional.of(original.evidence()))));
        });

    try {
      assertThat(writerLocked.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(writerAppended.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(readerStarted.await(30, TimeUnit.SECONDS)).isTrue();
      int exactWriterPid = writerPid.get(10, TimeUnit.SECONDS);
      int exactReaderPid = readerPid.get(10, TimeUnit.SECONDS);
      assertThat(exactReaderPid).isNotEqualTo(exactWriterPid);
      awaitBlockedReader(context.dsl(), exactReaderPid, exactWriterPid);
      releaseWriter.countDown();
      writer.get(30, TimeUnit.SECONDS);

      try {
        reader.get(30, TimeUnit.SECONDS);
        throw new AssertionError(
            "The exact old source snapshot must conflict after issuer advance");
      } catch (ExecutionException conflicted) {
        Status.Code code = Status.fromThrowable(conflicted.getCause()).getCode();
        assertThat(code).isIn(Status.Code.FAILED_PRECONDITION, Status.Code.UNAVAILABLE);
      }

      assertStatus(
          Status.Code.FAILED_PRECONDITION,
          () ->
              withPeer(() ->
                  context.owner().read(request(operation, Optional.of(original.evidence())))));

      var current = withPeer(() -> context.owner().read(request(UUID.randomUUID()))).evidence();
      assertThat(current.issuerAuthGeneration()).isEqualTo("2");
      assertThat(current.sourceVersion()).isEqualTo("2");
      assertThat(current.lastCommittedOutboxSequence()).isEqualTo("1");
      var event =
          (AccountAuthoritySourceEventV1Codec.IssuerEvent)
              AccountAuthoritySourceEventV1Codec.verify(current.sourceEvent().orElseThrow());
      assertThat(event.eventId()).isEqualTo(mutationRequestId);
      assertThat(event.requestId()).isEqualTo(mutationRequestId);
      assertThat(event.issuerAuthGeneration()).isEqualTo(current.issuerAuthGeneration());
      assertThat(event.sourceVersion()).isEqualTo(current.sourceVersion());
      assertThat(event.outboxSequence()).isEqualTo(current.lastCommittedOutboxSequence());
      assertThat(context.sourceHead()).containsEntry("current_generation", 2L);
      assertThat(context.sourceHead()).containsEntry("current_source_version", 2L);
      assertThat(context.sourceHead()).containsEntry("last_outbox_sequence", 1L);
    } finally {
      releaseWriter.countDown();
      executor.shutdown();
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        executor.shutdownNow();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  @Test
  void protectedReadDeadlineReleasesTheBlockedPostgresTransaction() throws Exception {
    var context = newTestContext();
    initializeCanonicalIssuer(context);
    var adapter = new AccountIssuerAuthoritySourceGrpcService(context.owner());
    try (var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reader = Executors.newSingleThreadExecutor()) {
      context
          .transaction()
          .executeWithoutResult(status -> {
            context
                .dsl()
                .execute("LOCK TABLE account_authority_generations IN ACCESS EXCLUSIVE MODE");
            int locker = context.dsl().fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
            var readPid = new CompletableFuture<Integer>();
            context.sources().captureNextReadBackendPid(readPid);
            var result =
                reader.submit(() -> {
                  try (var call =
                      Context.current().withDeadlineAfter(2, TimeUnit.SECONDS, scheduler)) {
                    return call.call(() ->
                        withPeer(() -> {
                          var observer = new RecordingObserver();
                          adapter.readCurrentIssuerAuthoritySource(
                              request(UUID.randomUUID()), observer);
                          return observer;
                        }));
                  }
                });
            try {
              int exactReaderPid = readPid.get(2, TimeUnit.SECONDS);
              String readerStarted = awaitBlockedReader(context.dsl(), exactReaderPid, locker);
              var observer = result.get(4, TimeUnit.SECONDS);
              assertThat(observer.error.getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
              assertThat(observer.observedValue).isFalse();
              awaitReleasedReader(context.dsl(), exactReaderPid, readerStarted, locker);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError("Issuer-read deadline test was interrupted", interrupted);
            } catch (ExecutionException | java.util.concurrent.TimeoutException failed) {
              throw new AssertionError(
                  "Database read must finish while its blocker still holds the lock", failed);
            }
          });
    }
    assertThat(
            withPeer(() -> context.owner().read(request(UUID.randomUUID())))
                .evidence()
                .issuerAuthGeneration())
        .isEqualTo("1");
  }

  @Test
  void fourSilentIssuerQueriesLoseTheirConnectionsAndReturnTheirSlots() throws Exception {
    assertSilentReadsRecover("account_authority_generations", 4, false);
  }

  @Test
  void silentIssuerQueriesReturnAllSlotsEvenWhenCancellationAlsoGoesSilent() throws Exception {
    assertSilentReadsRecover("account_authority_generations", 4, true);
  }

  @Test
  void silentCommitAlsoLosesItsConnectionAndReturnsItsSlot() throws Exception {
    assertSilentReadsRecover("COMMIT", 1, false);
  }

  private void assertSilentReadsRecover(String command, int readers, boolean stallCancel)
      throws Exception {
    var context = newTestContext();
    initializeCanonicalIssuer(context);
    var source = context.dataSource();
    var database = URI.create(Objects.requireNonNull(source.getUrl()).substring("jdbc:".length()));
    var slots =
        (Semaphore)
            Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    AccountIssuerSourceSnapshotReadOwner.class, "SOURCE_READ_SLOTS"));
    try (var relay = new IssuerReadRelay(database, command, readers, stallCancel);
        var main = new HikariDataSource()) {
      main.setJdbcUrl(relay.jdbcUrl(database));
      main.setUsername(source.getUsername());
      main.setPassword(source.getPassword());
      main.setDataSourceProperties(Objects.requireNonNull(source.getConnectionProperties()));
      HikariDataSource pool;
      try (var reads = new AccountIssuerSourceReadPool(main);
          var callers = Executors.newVirtualThreadPerTaskExecutor()) {
        var owner = reads.owner(NAMESPACE);
        pool =
            (HikariDataSource) Objects.requireNonNull(ReflectionTestUtils.getField(reads, "pool"));
        var stats = pool.getHikariPoolMXBean();
        assertThat(stats.getTotalConnections()).isZero();
        assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
        assertThat(pool.getMinimumIdle()).isZero();
        assertThat(pool.getConnectionTimeout()).isLessThanOrEqualTo(5_000);
        assertThat(pool.getDataSourceProperties())
            .containsEntry("cancelSignalTimeout", "1")
            .containsEntry("connectTimeout", "3")
            .containsEntry("socketTimeout", "6");
        // Start the data-socket deadline only after all the intended reader connections can
        // be borrowed. Cold pool creation competes with the five-second operation deadline
        // and could expire a reader before its chosen SQL ever reaches the relay.
        warmReadConnections(pool, readers);
        assertThat(stats.getTotalConnections()).isEqualTo(readers);
        assertThat(stats.getIdleConnections()).isEqualTo(readers);
        assertThat(stats.getActiveConnections()).isZero();
        assertThat(relay.remainingStalls()).isEqualTo(readers);
        var results = new ArrayList<Future<Duration>>();
        for (int i = 0; i < readers; i++) {
          results.add(
              callers.submit(() -> {
                long start = System.nanoTime();
                assertStatus(
                    Status.Code.DEADLINE_EXCEEDED,
                    () -> withPeer(() -> owner.read(request(UUID.randomUUID()))));
                return Duration.ofNanos(System.nanoTime() - start);
              }));
        }
        assertThat(relay.awaitStalls())
            .as(
                "%s: %d of %d expected reply stalls not observed",
                command, relay.remainingStalls(), readers)
            .isTrue();
        long stalledAt = System.nanoTime();
        assertThat(stats.getActiveConnections()).isEqualTo(readers);
        assertThat(slots.availablePermits()).isEqualTo(4 - readers);
        if (readers == 4) {
          assertStatus(
              Status.Code.UNAVAILABLE,
              () -> withPeer(() -> owner.read(request(UUID.randomUUID()))));
        }
        for (var result : results) {
          // Allow half a second for dispatch of the five-second caller deadline on busy CI.
          assertThat(result.get(6, TimeUnit.SECONDS)).isLessThan(Duration.ofMillis(5_500));
        }
        // Six seconds of read inactivity plus one second of scheduling tolerance. With a
        // silent cancel socket, a cancellation can start just before the last data socket
        // times out and hold its connection lock for another second on loopback.
        // The driver shares one timer. A queued cancellation can be dropped when its
        // statement ends, but at least one must really have hit the silent socket.
        var cleanupLimit = Duration.ofSeconds(stallCancel ? 8 : 7);
        Awaitility.await()
            .atMost(cleanupLimit.minusNanos(System.nanoTime() - stalledAt))
            .until(() ->
                relay.clientsDisconnected()
                    && (!stallCancel || relay.silentCancelDisconnected())
                    && stats.getTotalConnections() == 0
                    && slots.availablePermits() == 4);
        relay.resume();
        assertThat(
                withPeer(() -> owner.read(request(UUID.randomUUID())))
                    .evidence()
                    .issuerAuthGeneration())
            .isEqualTo("1");
        assertThat(stats.getTotalConnections()).isOne();
      }
      assertThat(pool.isClosed()).isTrue();
      assertThat(main.getHikariPoolMXBean()).isNull();
      assertThat(main.getDataSourceProperties())
          .containsEntry("socketTimeout", "60")
          .doesNotContainKey("cancelSignalTimeout");
    }
  }

  private static void warmReadConnections(HikariDataSource pool, int remaining)
      throws SQLException {
    if (remaining == 0) return;
    // Retain each loan until the last connection has been opened; borrowing and closing
    // sequentially would only warm the same one. Every loan is closed before issuing reads.
    try (var connection = pool.getConnection()) {
      assertThat(connection.isValid(1)).isTrue();
      warmReadConnections(pool, remaining - 1);
    }
  }

  private static void initializeCanonicalIssuer(TestContext context) {
    context
        .transaction()
        .executeWithoutResult(status -> context.sources().initializeIssuerIfAbsent(ISSUER));
  }

  private TestContext newTestContext() {
    String schema = SCHEMA_PREFIX + "_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = POSTGRES.dataSource(schema);
    Flyway.configure()
        .dataSource(dataSource)
        .schemas(schema)
        .defaultSchema(schema)
        .locations("classpath:db/migration")
        .placeholders(Map.of("serviceSchema", schema))
        .load()
        .migrate();
    DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var transactionManager = new DataSourceTransactionManager(dataSource);
    var transaction = new TransactionTemplate(transactionManager);
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var sources = new BackendPidCapturingSourceRepository(dsl, generations, outbox);
    var owner =
        new AccountIssuerSourceSnapshotReadOwner(sources, dsl, transactionManager, NAMESPACE);
    return new TestContext(dsl, transaction, sources, owner, dataSource);
  }

  private static String awaitBlockedReader(DSLContext dsl, int readerPid, int writerPid)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      // The observer may itself hold a transaction; do not reuse a cached statistics snapshot.
      dsl.fetchOne("SELECT pg_stat_clear_snapshot()");
      var blockedReader =
          dsl.fetchOne(
              "SELECT backend_start::text FROM pg_stat_activity "
                  + "WHERE pid = ? AND pid <> pg_backend_pid() "
                  + "AND datname = current_database() AND wait_event_type = 'Lock' "
                  + "AND ? = ANY(pg_blocking_pids(pid)) LIMIT 1",
              readerPid,
              writerPid);
      if (blockedReader != null) {
        return Objects.requireNonNull(blockedReader.get(0, String.class));
      }
      Thread.sleep(25L);
    }
    throw new AssertionError(
        "The owned issuer source reader did not wait for the exact concurrent writer");
  }

  private static void awaitReleasedReader(
      DSLContext dsl, int readerPid, String readerStarted, int blockerPid)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < deadline) {
      dsl.fetchOne("SELECT pg_stat_clear_snapshot()");
      var cleanup =
          dsl.fetchSingle(
              "SELECT NOT EXISTS (SELECT 1 FROM pg_stat_activity "
                  + "WHERE pid = ? AND backend_start::text = ? AND datname = current_database() "
                  + "AND (xact_start IS NOT NULL OR state IS DISTINCT FROM 'idle')), "
                  + "NOT EXISTS (SELECT 1 FROM pg_locks WHERE pid = ? AND NOT granted), "
                  + "? = pg_backend_pid() AND EXISTS (SELECT 1 FROM pg_locks "
                  + "WHERE pid = pg_backend_pid() AND locktype = 'relation' "
                  + "AND relation = 'account_authority_generations'::regclass "
                  + "AND mode = 'AccessExclusiveLock' AND granted)",
              readerPid,
              readerStarted,
              readerPid,
              blockerPid);
      assertThat(cleanup.get(2, Boolean.class))
          .as("The exact blocker must still hold the issuer generation table lock")
          .isTrue();
      if (Boolean.TRUE.equals(cleanup.get(0, Boolean.class))
          && Boolean.TRUE.equals(cleanup.get(1, Boolean.class))) {
        return;
      }
      Thread.sleep(25L);
    }
    throw new AssertionError(
        "The owned issuer reader transaction or pending lock persisted while blocked");
  }

  private static void await(CountDownLatch latch, String failureMessage) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException(failureMessage);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failureMessage, interrupted);
    }
  }

  private static ReadCurrentIssuerAuthoritySourceRequest request(UUID operation) {
    return request(operation, ISSUER, Optional.empty());
  }

  private static ReadCurrentIssuerAuthoritySourceRequest request(
      UUID operation, Optional<AccountIssuerSourceSnapshotEvidence> expected) {
    return request(operation, ISSUER, expected);
  }

  private static ReadCurrentIssuerAuthoritySourceRequest request(
      UUID operation, String issuer, Optional<AccountIssuerSourceSnapshotEvidence> expected) {
    if (!ISSUER.equals(issuer)) {
      return ReadCurrentIssuerAuthoritySourceRequest.newBuilder()
          .setSchemaVersion(AccountIssuerSourceSnapshotEvidence.SCHEMA_VERSION)
          .setTargetNamespace(NAMESPACE)
          .setReconciliationOperationId(operation.toString())
          .setIssuerId(issuer)
          .build();
    }
    var typed =
        new AccountIssuerSourceSnapshotGrpcCodec.ReadRequest(
            operation, NAMESPACE, issuer, expected);
    return AccountIssuerSourceSnapshotGrpcCodec.toRequest(typed, NAMESPACE, CALLER);
  }

  private static <T> T withPeer(java.util.concurrent.Callable<T> call) throws Exception {
    GrpcPeerIdentity peer = GrpcPeerIdentity.parseUri(CALLER).orElseThrow();
    return Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).call(call);
  }

  private static void assertStatus(
      Status.Code expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOf(StatusRuntimeException.class)
        .satisfies(
            failure -> assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(expected));
  }

  private static final class RecordingObserver
      implements StreamObserver<AccountIssuerAuthoritySourceSnapshot> {
    private Status error;
    private boolean observedValue;
    private boolean completed;

    @Override
    public void onNext(AccountIssuerAuthoritySourceSnapshot ignored) {
      observedValue = true;
    }

    @Override
    public void onError(Throwable failure) {
      error = Status.fromThrowable(failure);
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }

  private record TestContext(
      DSLContext dsl,
      TransactionTemplate transaction,
      BackendPidCapturingSourceRepository sources,
      AccountIssuerSourceSnapshotReadOwner owner,
      DriverManagerDataSource dataSource) {
    private List<String> issuerRowImages() {
      return dsl.fetch(
              "SELECT 'generation:' || to_jsonb(r)::text || ':' || r.xmin::text "
                  + "FROM account_authority_generations r "
                  + "UNION ALL SELECT 'source:' || to_jsonb(r)::text || ':' || r.xmin::text "
                  + "FROM account_authority_source_records r "
                  + "UNION ALL SELECT 'stream:' || to_jsonb(r)::text || ':' || r.xmin::text "
                  + "FROM account_authority_outbox_streams r "
                  + "UNION ALL SELECT 'event:' || to_jsonb(r)::text || ':' || r.xmin::text "
                  + "FROM account_authority_outbox_events r ORDER BY 1")
          .getValues(0, String.class);
    }

    private Map<String, Object> sourceHead() {
      return Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT g.generation AS authority_generation, "
                      + "g.source_version AS authority_source_version, "
                      + "s.current_generation, s.current_source_version, s.last_outbox_sequence, "
                      + "stream.last_sequence AS stream_last_sequence, "
                      + "(SELECT count(*) FROM account_authority_outbox_events event "
                      + "WHERE event.outbox_stream_key = stream.outbox_stream_key) AS retained_events "
                      + "FROM account_authority_generations g "
                      + "JOIN account_authority_source_records s "
                      + "ON s.outbox_stream_key = 'account:auth-authority:v1:issuer/' || g.issuer_id "
                      + "JOIN account_authority_outbox_streams stream "
                      + "ON stream.outbox_stream_key = s.outbox_stream_key "
                      + "WHERE g.scope_kind = 'ISSUER' AND g.issuer_id = ?",
                  ISSUER),
              "Issuer source head query returned no row")
          .intoMap();
    }

    private Map<String, Object> allIssuerRows() {
      return Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT "
                      + "(SELECT count(*) FROM account_authority_generations WHERE scope_kind = 'ISSUER') AS generation_rows, "
                      + "(SELECT count(*) FROM account_authority_source_records WHERE scope_kind = 'ISSUER') AS source_rows, "
                      + "(SELECT count(*) FROM account_authority_outbox_streams WHERE outbox_stream_key LIKE 'account:auth-authority:v1:issuer/%') AS stream_rows, "
                      + "(SELECT count(*) FROM account_authority_outbox_events WHERE outbox_stream_key LIKE 'account:auth-authority:v1:issuer/%') AS event_rows"),
              "Issuer source row-count query returned no row")
          .intoMap();
    }
  }

  /** Captures only the next owner's real PostgreSQL backend before delegating the actual read. */
  private static final class BackendPidCapturingSourceRepository
      extends AccountAuthoritySourceEvidenceRepository {
    private final DSLContext dsl;
    private final AtomicReference<java.util.concurrent.CompletableFuture<Integer>> nextReadPid =
        new AtomicReference<>();

    private BackendPidCapturingSourceRepository(
        DSLContext dsl,
        AccountAuthorityGenerationRepository generations,
        AccountAuthorityOutboxRepository outbox) {
      super(dsl, generations, outbox);
      this.dsl = dsl;
    }

    private void captureNextReadBackendPid(
        java.util.concurrent.CompletableFuture<Integer> capturedPid) {
      if (!nextReadPid.compareAndSet(null, capturedPid)) {
        throw new IllegalStateException("A PostgreSQL owner-read PID capture is already armed");
      }
    }

    @Override
    public CanonicalIssuerSourceSnapshot readCurrentCanonicalIssuerSource(String exactIssuerId) {
      var capture = nextReadPid.getAndSet(null);
      if (capture != null) {
        try {
          if (!TransactionSynchronizationManager.isActualTransactionActive()
              || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
              || !Integer.valueOf(TransactionDefinition.ISOLATION_SERIALIZABLE)
                  .equals(
                      TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
            throw new IllegalStateException(
                "The captured Account owner read must use its writable SERIALIZABLE transaction");
          }
          var readerBackendPidRow =
              Objects.requireNonNull(
                  dsl.fetchOne("SELECT pg_backend_pid()"),
                  "Reader backend PID query returned no row");
          int backendPid =
              Objects.requireNonNull(
                  readerBackendPidRow.get(0, Integer.class),
                  "Reader backend PID query returned NULL");
          capture.complete(backendPid);
        } catch (RuntimeException failure) {
          capture.completeExceptionally(failure);
          throw failure;
        }
      }
      return super.readCurrentCanonicalIssuerSource(exactIssuerId);
    }
  }
}
