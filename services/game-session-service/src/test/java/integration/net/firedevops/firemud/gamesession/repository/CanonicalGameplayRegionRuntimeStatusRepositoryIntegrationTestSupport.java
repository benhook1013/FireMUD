package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Deadline;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListener;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

abstract class CanonicalGameplayRegionRuntimeStatusRepositoryIntegrationTestSupport {
  PostgreSQLContainer<?> postgresContainer() {
    throw new IllegalStateException("This suite uses the fork PostgreSQL template");
  }

  boolean usesForkDatabaseForTransfers() {
    return false;
  }

  abstract GenericContainer<?> redisContainer();

  static final UUID TENANT_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
  static final UUID OTHER_GAME_INSTANCE_ID =
      UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
  static final UUID CANONICAL_REGION_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
  static final UUID OPERATIONAL_REGION_ID = UUID.fromString("44444444-4444-4444-8444-444444444444");
  static final UUID CAPTURE_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
  static final String GRAPH_DIGEST = "a".repeat(64);
  static final String PREPARATION_DIGEST = "sha256:" + "b".repeat(64);
  static final String FIRST_LEASE_CORRELATION = "c".repeat(64);
  static final String SECOND_LEASE_CORRELATION = "d".repeat(64);
  static final int TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS = 128;
  static final long TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES = 128L * 1_048_576L;
  static final int TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS = 256;
  static final int TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS = 1024;

  @TempDir Path directory;

  DSLContext dsl;
  CanonicalGameplayRegionRuntimeStatusRepository repository;
  CanonicalGameplayRegionRuntimeStatusRepository.Source source;

  @BeforeAll
  void awaitRuntimeStatusPostgres() {
    if (usesForkDatabaseForTransfers()) {
      CanonicalGameplayAdmissionAbortCompositionFixture.prepareForkDatabase();
    } else {
      PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(postgresContainer());
    }
  }

  void migratePublicRuntimeStatusSchema() {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(postgresContainer().getDriverClassName());
    dataSource.setUrl(postgresContainer().getJdbcUrl());
    dataSource.setUsername(postgresContainer().getUsername());
    dataSource.setPassword(postgresContainer().getPassword());

    CanonicalGameplayIssuerTestFixtures.migrationConfiguration(
            dataSource,
            "public",
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .load()
        .migrate();

    dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    repository = new CanonicalGameplayRegionRuntimeStatusRepository(dsl);
  }

  private CanonicalGameplayAdmissionAbortCompositionFixture createTransferFixture(
      Candidate candidate, RedisClient redis) {
    if (usesForkDatabaseForTransfers()) {
      return CanonicalGameplayAdmissionAbortCompositionFixture.usingForkCurrentDatabase(
          candidate, redis);
    }
    var postgres = postgresContainer();
    var dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(postgres.getDriverClassName());
    String url = postgres.getJdbcUrl();
    dataSource.setUrl(url + (url.contains("?") ? "&" : "?") + "currentSchema=public");
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    return new CanonicalGameplayAdmissionAbortCompositionFixture(dataSource, candidate, redis);
  }

  @BeforeEach
  void selectFreshOwnerScopeWithoutDiscardingRetainedCustody() {
    source = source(UUID.randomUUID(), CAPTURE_ID);
  }

  static void assertDatabaseWaitsFor(DSLContext sql, int blockerPid) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    // One deadline bounds the whole probe, connection acquisition included, so the caller can
    // always release its blocker when the observation window ends.
    var probes = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try {
      do {
        var probe =
            probes.submit(() ->
                sql.fetchSingle(
                        "SELECT EXISTS (SELECT 1 FROM pg_stat_activity"
                            + " WHERE datname=current_database() AND wait_event_type='Lock'"
                            + " AND ? = ANY(pg_blocking_pids(pid)))",
                        blockerPid)
                    .get(0, Boolean.class));
        long remaining = deadline - System.nanoTime();
        try {
          if (Boolean.TRUE.equals(probe.get(Math.max(1, remaining), TimeUnit.NANOSECONDS))) return;
        } catch (java.util.concurrent.TimeoutException expired) {
          probe.cancel(true);
          break;
        }
        Thread.sleep(10);
      } while (System.nanoTime() < deadline);
    } finally {
      // Never wait for a stalled probe; it cannot hold the caller's blocker.
      probes.shutdownNow();
    }
    throw new AssertionError("The competing transaction did not wait on the held PostgreSQL row");
  }

  static void awaitGate(CountDownLatch gate, Future<?> worker, String message) throws Exception {
    if (gate.await(3, TimeUnit.SECONDS)) return;
    if (worker.isDone()) worker.get();
    throw new AssertionError(message);
  }

  static void assertSqlGuard(Runnable action) {
    assertThatThrownBy(action::run)
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> assertThat(failure.getSQLState()).isEqualTo("23514"));
  }

  static void assertTransferHistoryGuard(Runnable action, String message) {
    assertThatThrownBy(action::run)
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage()).contains(message);
            });
  }

  static String sqlStateOf(Runnable action) {
    try {
      action.run();
      return "COMMITTED";
    } catch (RuntimeException failure) {
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof org.postgresql.util.PSQLException postgresFailure)
          return postgresFailure.getSQLState();
      }
      throw failure;
    }
  }

  static long transferDeadline() {
    return System.currentTimeMillis() + 5_000;
  }

  /** Holds the actual owner's SELECT FOR UPDATE after PostgreSQL has granted its row lock. */
  static final class RegionRowLockGate extends DefaultExecuteListener implements AutoCloseable {
    final AtomicBoolean first = new AtomicBoolean(true);
    final AtomicInteger pid = new AtomicInteger();
    final CountDownLatch locked = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);

    DSLContext attach(DSLContext sql) {
      return DSL.using(sql.configuration().derive(new DefaultExecuteListenerProvider(this)));
    }

    @Override
    public void executeEnd(ExecuteContext context) {
      String statement = context.sql();
      if (statement == null
          || !statement.contains("game_session_region_runtime_status")
          || !statement.contains("FOR UPDATE")
          || !first.compareAndSet(true, false)) return;
      try (var query = context.connection().createStatement();
          var result = query.executeQuery("SELECT pg_backend_pid()")) {
        assertThat(result.next()).isTrue();
        pid.set(result.getInt(1));
        locked.countDown();
        if (!resume.await(4, TimeUnit.SECONDS)) {
          throw new AssertionError("Region-row test gate was not released");
        }
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException("Could not observe actual PostgreSQL lock owner", failure);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Region-row test gate was interrupted", interrupted);
      }
    }

    void awaitLock() throws InterruptedException {
      assertThat(locked.await(3, TimeUnit.SECONDS)).isTrue();
    }

    int backendPid() {
      return pid.get();
    }

    void release() {
      resume.countDown();
    }

    @Override
    public void close() {
      release();
    }
  }

  /** Holds the first actual transfer INSERT after PostgreSQL has executed it but before commit. */
  static final class TransferInsertGate extends DefaultExecuteListener implements AutoCloseable {
    final AtomicBoolean first = new AtomicBoolean(true);
    final AtomicInteger pid = new AtomicInteger();
    final CountDownLatch inserted = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);

    DSLContext attach(DSLContext sql) {
      return DSL.using(sql.configuration().derive(new DefaultExecuteListenerProvider(this)));
    }

    @Override
    public void executeEnd(ExecuteContext context) {
      String statement = context.sql();
      if (statement == null
          || !statement
              .toLowerCase(java.util.Locale.ROOT)
              .startsWith("insert into game_session_region_owner_transfer (")
          || !first.compareAndSet(true, false)) return;
      try (var query = context.connection().createStatement();
          var result = query.executeQuery("SELECT pg_backend_pid()")) {
        assertThat(result.next()).isTrue();
        pid.set(result.getInt(1));
        inserted.countDown();
        if (!resume.await(4, TimeUnit.SECONDS)) {
          throw new AssertionError("Transfer-insert test gate was not released");
        }
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException("Could not observe transfer insert lock owner", failure);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Transfer-insert test gate was interrupted", interrupted);
      }
    }

    void awaitInsert() throws InterruptedException {
      assertThat(inserted.await(3, TimeUnit.SECONDS)).isTrue();
    }

    int backendPid() {
      return pid.get();
    }

    void release() {
      resume.countDown();
    }

    @Override
    public void close() {
      release();
    }
  }

  /** Stops a real bridge transaction only after its inventory-clock lock was granted. */
  static final class InventoryRowLockGate extends DefaultExecuteListener implements AutoCloseable {
    final AtomicBoolean armed = new AtomicBoolean();
    final AtomicInteger pid = new AtomicInteger();
    final CountDownLatch locked = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);

    void arm() {
      armed.set(true);
    }

    @Override
    public void executeEnd(ExecuteContext context) {
      String statement = context.sql();
      if (statement == null
          || !statement.contains("game_session_canonical_binding_inventory_clock")
          || !statement.contains("FOR UPDATE")
          || !armed.compareAndSet(true, false)) return;
      try (var query = context.connection().createStatement();
          var result = query.executeQuery("SELECT pg_backend_pid()")) {
        assertThat(result.next()).isTrue();
        pid.set(result.getInt(1));
        locked.countDown();
        if (!resume.await(4, TimeUnit.SECONDS))
          throw new AssertionError("Inventory-row test gate was not released");
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException("Could not observe actual inventory lock owner", failure);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Inventory-row test gate was interrupted", interrupted);
      }
    }

    void awaitLock() throws InterruptedException {
      assertThat(locked.await(3, TimeUnit.SECONDS)).isTrue();
    }

    int backendPid() {
      return pid.get();
    }

    void release() {
      resume.countDown();
    }

    @Override
    public void close() {
      release();
    }
  }

  TransferSqlProof withCapacityBudget(int maximumRecords, long maximumBindingBytes)
      throws Exception {
    return new TransferSqlProof(maximumRecords, maximumBindingBytes, maximumRecords);
  }

  TransferSqlProof withTransferHistoryBudget(int maximumTransfers, int maximumItems)
      throws Exception {
    return new TransferSqlProof(
        new DefaultExecuteListener(),
        TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
        TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
        TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
        maximumTransfers,
        maximumItems);
  }

  /**
   * Actual SQL, candidate/issuer/region and capacity/transfer owners over physical PostgreSQL and
   * Redis. Account lease/reservation/OPEN, World/Entity RPC content, grant and attestor custody are
   * controlled inputs. This proves SQL serialization/retention, not Account issuance or activation.
   * Owners use the required named Redis principal; ACL qualification belongs to separate proof.
   */
  enum OtherCandidate {
    INCLUDE
  }

  final class TransferSqlProof implements AutoCloseable {
    enum InitialCharge {
      IMMEDIATE,
      DEFERRED
    }

    final Clock clock = Clock.systemUTC();
    final RedisClient redis;
    final RedisURI coordinationUri;
    final CanonicalGameplayAdmissionAbortCompositionFixture fixture;
    final CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources upstream;
    final DSLContext sql;
    final CanonicalGameplayTenantGameplayTagRepository tags;
    final RedisScriptCatalog scripts;
    final CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource admission;
    final CanonicalGameplayRegionRuntimeStatusRepository.Source scope;
    final CanonicalGameplayRegionRuntimeStatus prior;
    final OriginalNewCapacityExecution execution;
    private final Map<
            UUID, CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource>
        independentAdmissions = new HashMap<>();
    final CanonicalGameplayRegionOwnerCompositionFixture.ExistingBinding region;
    final net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision
        otherDecision;
    final CanonicalGameplayRegionOwnerCompositionFixture.ExistingBinding otherRegion;
    final CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
        otherAdmission;
    CanonicalGameplayRegionOwnerTransferRepository transfers;
    CanonicalGameplayProtectedIncarnationReceiver receiver;
    CanonicalGameplayRegionOwnerTransferCoordinator coordinator;

    TransferSqlProof() throws Exception {
      this(new DefaultExecuteListener());
    }

    TransferSqlProof(Duration accountEvidenceRemainingWindow) throws Exception {
      this(
          new DefaultExecuteListener(),
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS,
          TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS,
          false,
          accountEvidenceRemainingWindow,
          InitialCharge.IMMEDIATE);
    }

    TransferSqlProof(OtherCandidate mode) throws Exception {
      this(
          new DefaultExecuteListener(),
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS,
          TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS,
          false,
          null,
          InitialCharge.DEFERRED,
          java.util.Objects.requireNonNull(mode) == OtherCandidate.INCLUDE);
    }

    TransferSqlProof(boolean useTypedCapacityLease) throws Exception {
      this(
          new DefaultExecuteListener(),
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS,
          TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS,
          useTypedCapacityLease,
          null,
          InitialCharge.IMMEDIATE);
    }

    TransferSqlProof(int maximumRecords, long maximumBindingBytes) throws Exception {
      this(maximumRecords, maximumBindingBytes, maximumRecords);
    }

    TransferSqlProof(int maximumRecords, long maximumBindingBytes, int maximumRetainedRecords)
        throws Exception {
      this(
          new DefaultExecuteListener(),
          maximumRecords,
          maximumBindingBytes,
          maximumRetainedRecords);
    }

    TransferSqlProof(
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords,
        InitialCharge initialCharge)
        throws Exception {
      this(
          new DefaultExecuteListener(),
          maximumRecords,
          maximumBindingBytes,
          maximumRetainedRecords,
          TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS,
          TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS,
          false,
          null,
          initialCharge);
    }

    TransferSqlProof(DefaultExecuteListener listener) throws Exception {
      this(
          listener,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
          TEST_CAPACITY_EVIDENCE_MAXIMUM_BINDING_BYTES);
    }

    TransferSqlProof(DefaultExecuteListener listener, int maximumRecords, long maximumBindingBytes)
        throws Exception {
      this(listener, maximumRecords, maximumBindingBytes, maximumRecords);
    }

    TransferSqlProof(
        DefaultExecuteListener listener,
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords)
        throws Exception {
      this(listener, maximumRecords, maximumBindingBytes, maximumRetainedRecords, false);
    }

    TransferSqlProof(
        DefaultExecuteListener listener,
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords,
        boolean withOtherCandidate)
        throws Exception {
      this(
          listener,
          maximumRecords,
          maximumBindingBytes,
          maximumRetainedRecords,
          TEST_TRANSFER_HISTORY_MAXIMUM_TRANSFERS,
          TEST_TRANSFER_HISTORY_MAXIMUM_ITEMS,
          false,
          null,
          InitialCharge.IMMEDIATE,
          withOtherCandidate);
    }

    TransferSqlProof(
        DefaultExecuteListener listener,
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords,
        int maximumTransfers,
        int maximumItems)
        throws Exception {
      this(
          listener,
          maximumRecords,
          maximumBindingBytes,
          maximumRetainedRecords,
          maximumTransfers,
          maximumItems,
          false,
          null,
          InitialCharge.IMMEDIATE);
    }

    private TransferSqlProof(
        DefaultExecuteListener listener,
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords,
        int maximumTransfers,
        int maximumItems,
        boolean useTypedCapacityLease,
        Duration accountEvidenceRemainingWindow,
        InitialCharge initialCharge)
        throws Exception {
      this(
          listener,
          maximumRecords,
          maximumBindingBytes,
          maximumRetainedRecords,
          maximumTransfers,
          maximumItems,
          useTypedCapacityLease,
          accountEvidenceRemainingWindow,
          initialCharge,
          false);
    }

    private TransferSqlProof(
        DefaultExecuteListener listener,
        int maximumRecords,
        long maximumBindingBytes,
        int maximumRetainedRecords,
        int maximumTransfers,
        int maximumItems,
        boolean useTypedCapacityLease,
        Duration accountEvidenceRemainingWindow,
        InitialCharge initialCharge,
        boolean withOtherCandidate)
        throws Exception {
      String password = UUID.randomUUID().toString();
      try (var administrator =
              RedisClient.create(
                  RedisURI.create(
                      redisContainer().getHost(), redisContainer().getMappedPort(6379)));
          var connection = administrator.connect(ByteArrayCodec.INSTANCE)) {
        connection.sync().flushdb();
        connection
            .sync()
            .aclSetuser(
                "gamesession_coord_app",
                new AclSetuserArgs()
                    .reset()
                    .on()
                    .addPassword(password)
                    .keyPattern("session:game:*")
                    .keyPattern("tick:*")
                    .keyPattern("tick-executor-lease:*")
                    .addCommand(CommandType.HELLO)
                    .addCommand(CommandType.PING)
                    .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
                    .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
                    .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
                    .addCommand(CommandType.EVALSHA)
                    .addCommand(CommandType.TYPE)
                    .addCommand(CommandType.PTTL)
                    .addCommand(CommandType.GET)
                    .addCommand(CommandType.SET)
                    .addCommand(CommandType.SADD)
                    .addCommand(CommandType.SISMEMBER)
                    .addCommand(CommandType.HGET)
                    .addCommand(CommandType.HGETALL)
                    .addCommand(CommandType.HSET)
                    .addCommand(CommandType.HLEN)
                    .addCommand(CommandType.HDEL)
                    .addCommand(CommandType.PEXPIRE)
                    .addCommand(CommandType.EXISTS)
                    .addCommand(CommandType.DEL)
                    .addCommand(CommandType.TIME));
      }
      coordinationUri =
          RedisURI.Builder.redis(redisContainer().getHost(), redisContainer().getMappedPort(6379))
              .withAuthentication("gamesession_coord_app", password)
              .withTimeout(Duration.ofSeconds(5))
              .build();
      redis = PinnedRedisClient.create(coordinationUri);
      CanonicalGameplayAdmissionAbortCompositionFixture acquiredFixture = null;
      CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources
          acquiredUpstream = null;
      try {
        redis.setOptions(ClientOptions.builder().autoReconnect(false).build());
        var candidate =
            new Candidate(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "SHARED",
                UUID.randomUUID(),
                1L,
                UUID.randomUUID(),
                UUID.randomUUID(),
                BigInteger.ONE,
                GameSessionAccountDelegationProfile.ISSUER,
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.valueOf(128));
        fixture = createTransferFixture(candidate, redis);
        acquiredFixture = fixture;
        sql =
            DSL.using(
                fixture
                    .dsl()
                    .configuration()
                    .deriveAppending(
                        listener,
                        new DefaultExecuteListener() {
                          @Override
                          public void resultEnd(ExecuteContext context) {
                            String query = context.sql();
                            var result = context.result();
                            if (query != null
                                && query.contains("JOIN game_session_region_runtime_status r")
                                && result != null) {
                              assertThat(result.fields())
                                  .extracting(org.jooq.Field::getName)
                                  .as("current transfer observation has unambiguous field names")
                                  .doesNotHaveDuplicates();
                            }
                          }
                        }));
        tags = new CanonicalGameplayTenantGameplayTagRepository(sql, "test", 1);
        scripts =
            RedisScriptCatalog.fromContributions(
                List.of(
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayOriginalNewCandidateRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayAccountMemberRepairRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayRegionLeaseRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayCapacityOriginCustodyRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution()));
        // Start the controlled source servers before issuing the lease used by the candidate.
        String otherSeed = "two-origin-transfer";
        if (withOtherCandidate) {
          fixture.prepareOtherControllerNew(otherSeed);
          otherDecision = fixture.otherControllerDecision(otherSeed, true);
        } else {
          otherDecision = null;
        }
        var originalSourceDecision =
            fixture.originalPreparedDecisionWithControlledAccountLease(withOtherCandidate);
        upstream =
            withOtherCandidate
                ? new CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources(
                    sql, originalSourceDecision, otherDecision, directory)
                : new CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources(
                    sql, originalSourceDecision, directory);
        acquiredUpstream = upstream;
        var decision =
            useTypedCapacityLease
                ? fixture.originalPreparedDecisionWithControlledCapacityLease()
                : withOtherCandidate
                    ? originalSourceDecision
                    : fixture.originalPreparedDecisionWithControlledAccountLease();
        var inventory = new CanonicalGameplayBindingInventoryRepository(sql);
        CanonicalGameplayOriginalNewCandidateRedisOwnerFactory.create(
                redis, scripts, inventory, tags)
            .installOnce(decision);
        fixture.acknowledgeOriginalIssuer();
        new CanonicalGameplayAccountMemberRepairOwner(sql, redis, scripts)
            .repair(fixture.transitionId());
        region =
            CanonicalGameplayRegionOwnerCompositionFixture.installExistingOriginalCandidate(
                sql,
                redis,
                coordinationUri,
                fixture.transitionId(),
                upstream.request,
                upstream.resolver,
                upstream.entity);
        if (withOtherCandidate) {
          fixture.projectOtherControllerNew(otherSeed);
          CanonicalGameplayOriginalNewCandidateRedisOwnerFactory.create(
                  redis, scripts, inventory, tags)
              .installOnce(otherDecision);
          fixture.acknowledgeOtherControllerNew(otherSeed);
          new CanonicalGameplayAccountMemberRepairOwner(sql, redis, scripts)
              .repair(otherDecision.bindingDecisionId());
          otherRegion =
              CanonicalGameplayRegionOwnerCompositionFixture.installAdditionalOriginalCandidate(
                  region,
                  otherDecision.bindingDecisionId(),
                  upstream.request(otherDecision.bindingDecisionId()));
          otherAdmission = inventory.readOriginalNewFinalAdmissionSource(otherDecision);
        } else {
          otherRegion = null;
          otherAdmission = null;
        }
        admission = inventory.readOriginalNewFinalAdmissionSource(decision);
        scope = region.installation().source;
        prior = new CanonicalGameplayRegionRuntimeStatusRepository(sql).find(scope).orElseThrow();
        var assignment = tags.assignmentForTransition(admission.candidate().bindingDecisionId());
        sql.execute(
            "INSERT INTO game_session_capacity_evidence_budget"
                + " (tenant_id,maximum_records,maximum_binding_bytes,maximum_retained_records) VALUES"
                + " (?,?,?,?) ON CONFLICT DO NOTHING",
            assignment.tenantId(),
            maximumRecords,
            maximumBindingBytes,
            maximumRetainedRecords);
        sql.execute(
            "INSERT INTO game_session_region_transfer_history_budget"
                + " (tenant_id,maximum_transfers,maximum_items) VALUES (?,?,?)",
            assignment.tenantId(),
            maximumTransfers,
            maximumItems);
        execution = newControlledExecution(accountEvidenceRemainingWindow);
        if (useTypedCapacityLease) {
          assertThat(execution.request().evidence().fields().get("authorityTuple"))
              .isEqualTo(admission.candidate().leaseEvidence().carrier().get("authorityTuple"));
          assertThat(
                  capacity(sql)
                      .requireRequestBinding(admission, execution.request(), transferDeadline()))
              .isEqualTo(
                  new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                      execution.selectedOwnerId(), execution.selectedOwnerFence()));
        }
        if (initialCharge == InitialCharge.IMMEDIATE) precharge(execution);
        recreateTransferOwners();
      } catch (Exception | Error setupFailure) {
        // A failed constructor never reaches its owner's try-with-resources.
        // Rethrowing inside this scope preserves the setup failure and suppresses close failures.
        try (AutoCloseable redisClose = () -> redis.shutdown(Duration.ZERO, Duration.ofSeconds(2));
            var fixtureClose = acquiredFixture;
            var upstreamClose = acquiredUpstream) {
          throw setupFailure;
        }
      }
    }

    void replayBridge() {
      var replayed = region.owner().bridge(region.installation());
      assertThat(replayed.obligation()).isEqualTo(region.acknowledgement().obligation());
    }

    void freezeWithCommittedOriginExecution(CanonicalGameplayCapacityOrigin origin)
        throws Exception {
      try (var credential =
              new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                  admission.candidate(), clock);
          var raw = credential.template();
          var template = raw.bindCapacityExecution(execution)) {
        var account = controlledAccountOpen();
        var issuer = issuerOpen();
        var deadline = OperationDeadline.start(clock, transferDeadline());
        var owner = capacity(sql);
        var claim =
            owner.authorizeAccountSendOwned(
                admission,
                execution.request(),
                new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                    execution.selectedOwnerId(), execution.selectedOwnerFence()),
                deadline,
                origin);
        assertThat(claim.disposition()).isEqualTo(SendDisposition.AUTHORIZE_NEW);
        claim.finish().accept(true);
        requireExactSendWitness(sql, execution);
        owner.authorizeWithOrigin(
            admission, template, account, issuer, execution, deadline, origin);
        var custody = new CanonicalGameplayCapacityOriginRepository(sql).read(origin);
        var finalOwner =
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(redis, scripts, clock, tags)
                .forOrigin(origin, custody);
        try (var finalReadback =
            finalOwner.finalizeOriginalNewOnce(
                admission, template, account, issuer, execution, transferDeadline())) {
          UUID id = begin();
          var captured = transfers.within(transferDeadline(), ignored -> transfers.capture(id));
          assertThat(captured)
              .extracting(item -> item.execution().digest())
              .containsExactly(execution.digest());
          new CanonicalGameplayBindingInventoryRepository(sql)
              .commitOriginalNewFinalAdmission(finalReadback);
        }
        assertThat(executionState(execution)).isEqualTo("COMMITTED");
      }
    }

    OriginalNewCapacityExecution newControlledExecution() {
      return newControlledExecution(null);
    }

    OriginalNewCapacityExecution newControlledExecution(Duration accountEvidenceRemainingWindow) {
      Clock evidenceClock = clock;
      if (accountEvidenceRemainingWindow != null) {
        if (accountEvidenceRemainingWindow.isZero()
            || accountEvidenceRemainingWindow.isNegative()
            || accountEvidenceRemainingWindow.compareTo(Duration.ofSeconds(15)) >= 0) {
          throw new IllegalArgumentException("A shorter positive evidence window is required");
        }
        // The controlled capacity factory evaluates evidence at the supplied time and gives it
        // a 15-second maximum lifetime.
        evidenceClock =
            Clock.offset(clock, accountEvidenceRemainingWindow.minus(Duration.ofSeconds(15)));
      }
      var controlled =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(
              admission, evidenceClock);
      return withSelectedOwner(controlled);
    }

    /** Prepares a separate durable provisional origin in the same tenant and region. */
    OriginalNewCapacityExecution newIndependentControlledOriginExecution() {
      return newIndependentControlledOriginExecution("capacity-origin-" + UUID.randomUUID());
    }

    OriginalNewCapacityExecution newIndependentControlledOriginExecution(String seed) {
      // Account lease evidence requires a version-4 request UUID.
      fixture.prepareOtherControllerNew(seed, UUID.randomUUID(), UUID.randomUUID());
      var operation = fixture.otherOperation(seed);
      var request = operation.request();
      var candidate = request.candidate();
      var generation = operation.preparedTransition().bindingGeneration();
      var target = admission.candidate().targetEvidence();
      fixture.projectOtherControllerNew(seed);
      var lease =
          CanonicalGameplayAdmissionAbortCompositionFixture.controlledLeaseEvidence(
              candidate, generation, target, request.requestId());
      var decision =
          new CanonicalGameplayAdmissionDecision(
              request.transitionId(), lease, candidate, generation, null, target);
      var inventory = new CanonicalGameplayBindingInventoryRepository(sql);
      CanonicalGameplayOriginalNewCandidateRedisOwnerFactory.create(redis, scripts, inventory, tags)
          .installOnce(decision);
      new CanonicalGameplayAccountMemberRepairOwner(sql, redis, scripts)
          .repair(request.transitionId());
      var issuerReadback = fixture.projectOtherControllerNew(seed);
      new CanonicalGameplayIssuerBindingLocalAcknowledgementRepository(
              sql, fixture.currentIssuerSource())
          .acknowledge(issuerReadback);
      var installation =
          region
              .owner()
              .installForTransition(
                  region.installation(),
                  request.transitionId(),
                  upstream.registerSecondPlacement(candidate.characterId()));
      region.owner().bridge(installation);
      var prepared = inventory.readOriginalNewFinalAdmissionSource(decision);
      independentAdmissions.put(request.transitionId(), prepared);
      return withSelectedOwner(
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacity(
              prepared, clock));
    }

    record CalibrationSelection(OriginalNewCapacityExecution execution, UUID issuerOperationId) {}

    CalibrationSelection newCalibrationSelection() {
      String seed = "capacity-calibration-selected-" + UUID.randomUUID();
      var execution = newIndependentControlledOriginExecution(seed);
      return new CalibrationSelection(execution, fixture.otherOperation(seed).operationId());
    }

    OriginalNewCapacityExecution newMismatchedRequestExecution() {
      return withSelectedOwner(
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.controlledCapacityForOrigin(
              admission, clock, UUID.randomUUID()));
    }

    CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource sourceFor(
        OriginalNewCapacityExecution original) {
      return independentAdmissions.getOrDefault(original.transitionId(), admission);
    }

    private OriginalNewCapacityExecution withSelectedOwner(
        OriginalNewCapacityExecution controlled) {
      return new OriginalNewCapacityExecution(
          controlled.request(),
          controlled.reservation(),
          controlled.transitionId(),
          controlled.candidateDigest(),
          prior.ownerInstanceId(),
          prior.executorFence().longValueExact());
    }

    CanonicalGameplayRegionOwnerTransferRepository transfers(DSLContext context) {
      return new CanonicalGameplayRegionOwnerTransferRepository(context, clock, tags);
    }

    CanonicalGameplayOriginalNewCapacityExecutionOwner capacity(DSLContext context) {
      return new CanonicalGameplayOriginalNewCapacityExecutionOwner(
          context, redis, scripts, clock, tags);
    }

    void recreateTransferOwners() throws Exception {
      transfers = transfers(sql);
      receiver =
          new CanonicalGameplayControlledRegionTransferObservationFixture(clock)
              .receiver(transfers, tags);
      coordinator =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              sql, clock, transfers, capacity(sql), receiver);
    }

    UUID begin() {
      return transfers.within(transferDeadline(), ignored -> transfers.begin(scope, prior));
    }

    void seedUndeliveredDispatch(OriginalNewCapacityExecution original) {
      // Controlled crash-window storage seed only. No guard is disabled, no AUTHORIZED result is
      // invented, and this is not the real authorize path exercised by the two row-lock races.
      precharge(original);
      insertExecution(original, "INSTALL_DISPATCHED", null);
    }

    net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
        authorizeAccountSend(OriginalNewCapacityExecution original) {
      var assignment = tags.assignmentForTransition(original.transitionId());
      var disposition =
          capacity(sql)
              .authorizeAccountSend(
                  sourceFor(original),
                  original.request(),
                  new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                      original.selectedOwnerId(), original.selectedOwnerFence()),
                  transferDeadline());
      if (disposition
          == net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
              .EXPIRED_UNSENT) return disposition;
      requireExactSendWitness(sql, original);
      if (!assignment.tenantId().equals(original.request().identity().tenantId()))
        throw new IllegalStateException("Controlled known send differs from its assigned tenant");
      return disposition;
    }

    void settle(OriginalNewCapacityExecution original, UUID denial) {
      var disposition = authorizeAccountSend(original);
      if (disposition
          == net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
              .EXPIRED_UNSENT) {
        throw new IllegalStateException("Account denial requires a possible send");
      }
      var assignment = tags.assignmentForTransition(original.transitionId());
      sql.transaction(configuration ->
          CanonicalGameplayCapacityEvidenceBudget.settleDenied(
              DSL.using(configuration),
              original.request(),
              original.candidateDigest(),
              new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                  original.selectedOwnerId(), original.selectedOwnerFence()),
              assignment.tenantGameplayTag(),
              new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denial)));
    }

    void precharge(OriginalNewCapacityExecution original) {
      if (sql.fetchOne(
              "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
              original.request().admissionAttemptId())
          != null) return;
      capacity(sql)
          .precharge(
              sourceFor(original),
              original.request(),
              new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                  original.selectedOwnerId(), original.selectedOwnerFence()),
              transferDeadline());
    }

    /** Exact controlled charge for raw dispatch before and after region transfer. */
    void retainExactChargeForControlledSeed(OriginalNewCapacityExecution original) {
      if (!admission.candidateDigest().equals(original.candidateDigest())
          || !admission.candidate().bindingDecisionId().equals(original.transitionId()))
        throw new IllegalStateException("Exact candidate is required for a controlled charge");
      if (sql.fetchOne(
              "SELECT 1 FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
              original.request().admissionAttemptId())
          != null) return;
      var request = original.request();
      var identity = request.identity();
      sql.execute(
          "INSERT INTO game_session_capacity_evidence_charge"
              + " (admission_attempt_id,tenant_id,request_id,admission_id,capacity_rearm_fence,"
              + " mutation_digest,candidate_digest,selected_owner_id,selected_owner_fence,reserved_binding_bytes,"
              + " account_send_state,account_send_evidence_expires_at)"
              + " VALUES (?,?,?,?,?,?,?,?,?,1048576,'UNCLAIMED',CAST(? AS timestamptz))",
          request.admissionAttemptId(),
          identity.tenantId(),
          identity.requestId(),
          identity.admissionId(),
          request.capacityRearmFence(),
          request.mutationDigest(),
          original.candidateDigest(),
          original.selectedOwnerId(),
          original.selectedOwnerFence(),
          java.time.OffsetDateTime.ofInstant(
              request.evidence().expiresAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
              java.time.ZoneOffset.UTC));
    }

    void insertExecution(
        OriginalNewCapacityExecution original, String status, byte[] terminalReadback) {
      var disposition = authorizeAccountSend(original);
      if (disposition
          == net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
              .EXPIRED_UNSENT)
        throw new IllegalStateException("Controlled known send expired before its send witness");
      insertExecution(sql, original, status, terminalReadback);
    }

    void insertExecution(
        DSLContext context,
        OriginalNewCapacityExecution original,
        String status,
        byte[] terminalReadback) {
      requireExactSendWitness(context, original);
      insertRawExecution(context, original, status, terminalReadback);
    }

    /** Reaches PostgreSQL's own INSERT guard in negative custody tests. */
    void insertRawExecution(
        DSLContext context,
        OriginalNewCapacityExecution original,
        String status,
        byte[] terminalReadback) {
      context.execute(
          "INSERT INTO game_session_original_new_capacity_execution"
              + " (tenant_id,request_id,admission_id,admission_attempt_id,transition_id,capacity_rearm_fence,"
              + " reservation_id,reservation_fence,mutation_digest,execution_digest,canonical_execution,"
              + " selected_owner_id,selected_owner_fence,tenant_gameplay_tag,status,terminal_readback)"
              + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
          original.request().identity().tenantId(),
          original.request().identity().requestId(),
          original.request().identity().admissionId(),
          original.request().admissionAttemptId(),
          original.transitionId(),
          original.request().capacityRearmFence(),
          original.reservation().reservationId(),
          original.reservation().reservationFence(),
          original.request().mutationDigest(),
          original.digest(),
          original.canonicalBytes(),
          original.selectedOwnerId(),
          original.selectedOwnerFence(),
          tags.assignmentForTransition(original.transitionId()).tenantGameplayTag(),
          status,
          terminalReadback);
    }

    private void requireExactSendWitness(
        DSLContext context, OriginalNewCapacityExecution original) {
      var sendWitness =
          context.fetchOne(
              "SELECT account_send_state,selected_owner_id,selected_owner_fence,candidate_digest"
                  + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
              original.request().admissionAttemptId());
      if (sendWitness == null
          || !"MAY_HAVE_SENT".equals(sendWitness.get("account_send_state", String.class))
          || !original.selectedOwnerId().equals(sendWitness.get("selected_owner_id", String.class))
          || !Long.valueOf(original.selectedOwnerFence())
              .equals(sendWitness.get("selected_owner_fence", Long.class))
          || !original.candidateDigest().equals(sendWitness.get("candidate_digest", String.class)))
        throw new IllegalStateException(
            "Controlled execution seed requires the exact positive SQL send witness");
    }

    UUID insertRawFrozenTransfer(DSLContext context) {
      return insertRawFrozenTransfer(context, scope, prior);
    }

    UUID insertRawFrozenTransfer(
        DSLContext context,
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        CanonicalGameplayRegionRuntimeStatus owner) {
      UUID transferId = UUID.randomUUID();
      context.execute(
          "INSERT INTO game_session_region_owner_transfer"
              + " (transfer_id,tenant_id,game_instance_id,region_id,region_epoch,old_owner_id,old_owner_fence,"
              + " old_lease_correlation,source_digest,intent_digest,state) VALUES"
              + " (?,?,?,?,?,?,?,?,?,?,'FROZEN')",
          transferId,
          source.tenantId(),
          source.gameInstanceId(),
          source.regionId(),
          owner.regionEpoch(),
          owner.ownerInstanceId(),
          owner.executorFence().longValueExact(),
          owner.leaseTokenCorrelation(),
          CanonicalGameplayRegionOwnerTransferRepository.sourceDigest(source, owner),
          "sha256:" + "c".repeat(64));
      return transferId;
    }

    List<String> transferExecutionDigests(UUID id) {
      return sql.fetch(
              "SELECT execution_digest FROM game_session_region_owner_transfer_item"
                  + " WHERE transfer_id=? ORDER BY target_ordinal",
              id)
          .getValues(0, String.class);
    }

    void insertRawTransferItem(DSLContext context, UUID transferId, long ordinal) {
      insertRawTransferItem(context, transferId, ordinal, execution);
    }

    void insertRawTransferItem(
        DSLContext context, UUID transferId, long ordinal, OriginalNewCapacityExecution execution) {
      var assignment = tags.assignmentForTransition(execution.transitionId());
      insertRawTransferItem(context, transferId, ordinal, execution, assignment);
    }

    void insertRawTransferItem(
        DSLContext context,
        UUID transferId,
        long ordinal,
        CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
      insertRawTransferItem(context, transferId, ordinal, execution, assignment);
    }

    private void insertRawTransferItem(
        DSLContext context,
        UUID transferId,
        long ordinal,
        OriginalNewCapacityExecution execution,
        CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
      context.execute(
          "INSERT INTO game_session_region_owner_transfer_item"
              + " (transfer_id,target_ordinal,execution_digest,canonical_execution,candidate_digest,"
              + " tenant_gameplay_tag,workload_namespace,allocation_version) VALUES"
              + " (?,?,?,?,?,?,?,?)",
          transferId,
          ordinal,
          execution.digest(),
          execution.canonicalBytes(),
          execution.candidateDigest(),
          assignment.tenantGameplayTag(),
          assignment.workloadNamespace(),
          assignment.allocationVersion());
    }

    List<CanonicalGameplayRegionOwnerTransferRepository.Item> captureAndFence(UUID id) {
      return transfers.within(
          transferDeadline(),
          budget -> {
            var page = transfers.capture(id);
            assertThat(page.size()).isLessThanOrEqualTo(32);
            var owner = capacity(sql);
            for (var item : page) fence(item, owner, budget);
            return page;
          });
    }

    // Stage a large census fixture without requiring every physical fence to fit one operation.
    List<CanonicalGameplayRegionOwnerTransferRepository.Item> stageFencedPage(UUID id) {
      var page = transfers.within(transferDeadline(), ignored -> transfers.capture(id));
      assertThat(page.size()).isLessThanOrEqualTo(32);
      for (var item : page) fence(item);
      return page;
    }

    void fence(CanonicalGameplayRegionOwnerTransferRepository.Item item) {
      fence(item, capacity(sql));
    }

    void fence(
        CanonicalGameplayRegionOwnerTransferRepository.Item item,
        CanonicalGameplayOriginalNewCapacityExecutionOwner owner) {
      transfers.within(
          transferDeadline(),
          budget -> {
            fence(item, owner, budget);
            return null;
          });
    }

    private void fence(
        CanonicalGameplayRegionOwnerTransferRepository.Item item,
        CanonicalGameplayOriginalNewCapacityExecutionOwner owner,
        CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
      var before =
          receiver.observeForRegionOwnerTransfer(item.transferId(), item.ordinal(), budget);
      var dispatch = transfers.fenceDispatch(item, before);
      var actual =
          owner
              .forTransferBudget(budget)
              .fenceForTransfer(item, dispatch, budget.absoluteDeadlineMillis());
      var after = receiver.observeForRegionOwnerTransfer(item.transferId(), item.ordinal(), budget);
      transfers.retainFence(item, actual, before, after);
    }

    void verifyPage(UUID id) {
      transfers.within(
          transferDeadline(),
          budget -> {
            long cursor = transfers.verificationCursor(id);
            var page = transfers.page(id, cursor);
            assertThat(page.size()).isLessThanOrEqualTo(32);
            var owner = capacity(sql).forTransferBudget(budget);
            for (var item : page) verifyItem(item, owner, budget);
            return null;
          });
    }

    // Exercise page and cursor persistence without making fixture setup a throughput assertion.
    void stageVerifiedPage(UUID id) {
      var page =
          transfers.within(
              transferDeadline(), ignored -> transfers.page(id, transfers.verificationCursor(id)));
      assertThat(page.size()).isLessThanOrEqualTo(32);
      for (var item : page) {
        transfers.within(
            transferDeadline(),
            budget -> {
              verifyItem(item, capacity(sql).forTransferBudget(budget), budget);
              return null;
            });
      }
    }

    private void verifyItem(
        CanonicalGameplayRegionOwnerTransferRepository.Item item,
        CanonicalGameplayOriginalNewCapacityExecutionOwner owner,
        CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
      var before =
          receiver.observeForRegionOwnerTransfer(item.transferId(), item.ordinal(), budget);
      var actual = owner.readTransferFence(item, budget.absoluteDeadlineMillis());
      var after = receiver.observeForRegionOwnerTransfer(item.transferId(), item.ordinal(), budget);
      transfers.retainVerification(item, actual, before, after);
    }

    CanonicalGameplayRegionRuntimeStatus install(UUID id) {
      return install(coordinator, id, transferDeadline());
    }

    CanonicalGameplayRegionRuntimeStatus install(
        CanonicalGameplayRegionOwnerTransferCoordinator coordinator, UUID id, long deadline) {
      var preparation =
          new CanonicalGameplayRegionRuntimeStatusRepository(sql)
              .findTimelinePreparation(scope)
              .orElseThrow();
      // The SQL fixture controls the World observation and the synthetic successor grant.
      // Full handoff tests use the real bounded World and live Redis grant checks.
      return coordinator
          .install(
              id,
              scope,
              prior,
              "e".repeat(64),
              "game-session-service",
              "sql-proof-successor",
              deadline,
              null,
              preparation,
              null,
              budget -> budget::check,
              CanonicalGameplayOriginalNewCapacityExecutionBudget::check)
          .status();
    }

    OperationDeadline requireCalibrationGrant(
        CanonicalGameplayRegionLeaseRedisOwner leases,
        CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
        CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
      return leases.forInstallation(clock, budget).requireCurrentDeadline(grant);
    }

    CanonicalGameplayRegionRuntimeStatus installCalibrationTransfer(
        CanonicalGameplayRegionOwnerTransferCoordinator transfer,
        UUID transferId,
        CanonicalGameplayRegionLeaseRedisOwner leases,
        CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
        long deadline) {
      var preparation = region.installation().preparation;
      return transfer
          .install(
              transferId,
              scope,
              prior,
              grant.tokenCorrelation(),
              grant.ownerService(),
              grant.ownerInstanceId(),
              OperationDeadline.start(clock, deadline),
              preparation,
              null,
              budget -> budget::check,
              budget -> requireCalibrationGrant(leases, grant, budget))
          .status();
    }

    CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen() {
      return issuerOpen(fixture.originalOperationId());
    }

    CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen(UUID operationId) {
      var repository =
          new CanonicalGameplayIssuerAdmissionBarrierRepository(
              sql, tags, fixture.currentIssuerSource());
      return new CanonicalGameplayIssuerAdmissionBarrierRedisOwner(
              redis, scripts, repository, fixture.currentIssuerSource())
          .initializeAndRead(operationId);
    }

    CanonicalGameplayAccountInitialOpenProof.CurrentOpen controlledAccountOpen() {
      return controlledAccountOpen(admission);
    }

    CanonicalGameplayAccountInitialOpenProof.CurrentOpen controlledAccountOpen(
        CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source) {
      var binding = source.candidate().bindingIdentity();
      var assignment = tags.assignmentForTransition(source.candidate().bindingDecisionId());
      UUID initializer = UUID.randomUUID();
      String incarnation = "sha256:" + "a".repeat(64);
      String key =
          "session:game:account-admission:{"
              + assignment.tenantGameplayTag()
              + "}:"
              + binding.accountId()
              + ":"
              + binding.playableStateNamespaceId();
      Map<String, String> fields =
          Map.of(
              "schema",
              CanonicalGameplayAccountInitialBarrierValue.SCHEMA,
              "state",
              "OPEN",
              "accountId",
              binding.accountId().toString(),
              "tenantId",
              binding.tenantId().toString(),
              "playableStateNamespaceId",
              binding.playableStateNamespaceId().toString(),
              "tenantGameplayTag",
              assignment.tenantGameplayTag(),
              "ownerOperationId",
              initializer.toString(),
              "ownerFenceEpoch",
              "1",
              "incarnationDigest",
              incarnation);
      try (var connection = redis.connect(ByteArrayCodec.INSTANCE)) {
        fields.forEach(
            (field, value) -> connection.sync().hset(ascii(key), ascii(field), ascii(value)));
      }
      long now = clock.millis();
      return new CanonicalGameplayAccountInitialOpenProof.CurrentOpen(
          initializer,
          UUID.randomUUID(),
          UUID.randomUUID(),
          1L,
          binding.accountId(),
          binding.tenantId(),
          binding.playableStateNamespaceId(),
          key,
          BigInteger.ONE,
          BigInteger.ONE,
          incarnation,
          incarnation,
          incarnation,
          now,
          now + 60_000L,
          Deadline.after(60, TimeUnit.SECONDS),
          fields);
    }

    CanonicalGameplayRegionRuntimeStatus currentOwner() {
      return new CanonicalGameplayRegionRuntimeStatusRepository(sql).find(scope).orElseThrow();
    }

    String executionState(OriginalNewCapacityExecution original) {
      Record row =
          sql.fetchOne(
              "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                  + " execution_digest=?",
              original.digest());
      return row == null ? null : row.get(0, String.class);
    }

    boolean physicalExecutionExists(OriginalNewCapacityExecution original) {
      String tag = tags.assignmentForTransition(original.transitionId()).tenantGameplayTag();
      return physicalExecutionExists(original, tag);
    }

    boolean physicalExecutionExists(OriginalNewCapacityExecution original, String tag) {
      try (var connection = redis.connect(ByteArrayCodec.INSTANCE)) {
        return connection.sync().exists(physicalExecutionKey(original, tag)) != 0;
      }
    }

    String physicalExecutionState(OriginalNewCapacityExecution original) {
      try (var connection = redis.connect(ByteArrayCodec.INSTANCE)) {
        return new String(
            connection.sync().hget(physicalExecutionKey(original), ascii("state")),
            StandardCharsets.US_ASCII);
      }
    }

    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
        value = "VA_PRIMITIVE_ARRAY_PASSED_TO_OBJECT_VARARG",
        justification =
            "Lettuce uses byte[] as one binary key; the explicit byte[][] is a one-key varargs array.")
    void losePhysicalExecution(OriginalNewCapacityExecution original) {
      try (var connection = redis.connect(ByteArrayCodec.INSTANCE)) {
        assertThat(connection.sync().del(new byte[][] {physicalExecutionKey(original)}))
            .isEqualTo(1L);
      }
    }

    byte[] physicalExecutionKey(OriginalNewCapacityExecution original) {
      String tag = tags.assignmentForTransition(original.transitionId()).tenantGameplayTag();
      return physicalExecutionKey(original, tag);
    }

    byte[] physicalExecutionKey(OriginalNewCapacityExecution original, String tag) {
      return ascii(
          "session:game:capacity-execution:{"
              + tag
              + "}:"
              + original.request().admissionAttemptId());
    }

    void rawReplaceOwner(String owner, String correlation) {
      rawReplaceOwner(sql, owner, correlation);
    }

    void rawReplaceOwner(DSLContext context, String owner, String correlation) {
      context.execute(
          "UPDATE game_session_region_runtime_status SET"
              + " owner_instance_id=?,executor_fence=nextval('game_session_region_executor_fence_seq'),lease_token_correlation=?"
              + " WHERE tenant_id=? AND game_instance_id=? AND region_id=?",
          owner,
          correlation,
          scope.tenantId(),
          scope.gameInstanceId(),
          scope.regionId());
    }

    // Seeds the fields guarded by the SQL completion boundary. It provides no physical proof.
    void retainControlledTransferReceipt(UUID id) {
      String digest = "sha256:" + "a".repeat(64);
      UUID round = UUID.randomUUID();
      UUID nonce = UUID.randomUUID();
      sql.transaction(configuration -> {
        DSLContext transaction = DSL.using(configuration);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer"
                        + " SET incarnation_digest=?,verification_round=? WHERE transfer_id=?",
                    digest,
                    round,
                    id))
            .isEqualTo(1);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item"
                        + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?,fence_prepare_ids=ARRAY[]::uuid[]"
                        + " WHERE transfer_id=? AND fence_dispatch_id IS NULL",
                    UUID.randomUUID(),
                    digest,
                    id))
            .isEqualTo(1);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item"
                        + " SET fence_prepare_ids=array_append(fence_prepare_ids,?::uuid) WHERE transfer_id=?",
                    nonce,
                    id))
            .isEqualTo(1);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item"
                        + " SET fence_prepare_seal=? WHERE transfer_id=?",
                    nonce,
                    id))
            .isEqualTo(1);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item"
                        + " SET fence_apply_issued=true WHERE transfer_id=?",
                    id))
            .isEqualTo(1);
      });
      // The SQL-only fixture records its synthetic receipt after APPLY issuance commits.
      sql.transaction(configuration -> {
        DSLContext transaction = DSL.using(configuration);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer_item"
                        + " SET fence_readback=?,incarnation_digest=?,before_payload_digest=?,"
                        + " after_payload_digest=?,verified_round=? WHERE transfer_id=?",
                    ascii("controlled-readback"),
                    digest,
                    digest,
                    digest,
                    round,
                    id))
            .isEqualTo(1);
        assertThat(
                transaction.execute(
                    "UPDATE game_session_region_owner_transfer"
                        + " SET verification_cursor=0,verification_complete=true WHERE transfer_id=?",
                    id))
            .isEqualTo(1);
      });
    }

    CanonicalGameplayRegionRuntimeStatus rawCompleteAndInstall(
        UUID transferId, String owner, String correlation) {
      return rawCompleteAndInstall(transferId, owner, correlation, false);
    }

    CanonicalGameplayRegionRuntimeStatus rawCompleteAndInstall(
        UUID transferId, String owner, String correlation, boolean claimCompleteVerification) {
      var settings = fixture.databaseSettings();
      try (var connection =
          java.sql.DriverManager.getConnection(
              settings.url(), settings.username(), settings.password())) {
        connection.setAutoCommit(false);
        DSLContext transaction = DSL.using(connection, SQLDialect.POSTGRES);
        transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
        long fence =
            transaction
                .fetchSingle("SELECT nextval('game_session_region_executor_fence_seq') AS fence")
                .get("fence", Long.class);
        if (claimCompleteVerification) {
          transaction.execute(
              "UPDATE game_session_region_owner_transfer"
                  + " SET incarnation_digest=?,verification_round=?,verification_complete=true"
                  + " WHERE transfer_id=? AND state='FROZEN'",
              "sha256:" + "f".repeat(64),
              UUID.randomUUID(),
              transferId);
        }
        if (transaction.execute(
                "UPDATE game_session_region_owner_transfer SET"
                    + " state='COMPLETED',new_owner_id=?,new_owner_fence=?,new_lease_correlation=?"
                    + " WHERE transfer_id=? AND state='FROZEN'",
                owner,
                fence,
                correlation,
                transferId)
            != 1) throw new IllegalStateException("Expected one frozen transfer");
        Record installed =
            transaction.fetchOne(
                "UPDATE game_session_region_runtime_status SET"
                    + " executor_fence=?,lease_token_correlation=?,owner_service=?,owner_instance_id=?,"
                    + " updated_at=CURRENT_TIMESTAMP::timestamp WHERE tenant_id=? AND"
                    + " game_instance_id=? AND region_id=? AND tenant_region_tag=? AND"
                    + " canonical_region_id=? AND lifecycle_epoch=? AND lifecycle_row_version=? AND"
                    + " capture_id=? AND lifecycle_request_bytes=? AND graph_sha256=? AND"
                    + " preparation_input_digest=? AND region_epoch=? AND executor_fence=? AND"
                    + " lease_token_correlation=? AND owner_service=? AND owner_instance_id=? AND"
                    + " paused=? AND last_committed_tick_id=? AND last_committed_tick_batch_id IS"
                    + " NOT DISTINCT FROM ? RETURNING *",
                fence,
                correlation,
                "game-session-service",
                owner,
                prior.tenantId(),
                prior.gameInstanceId(),
                prior.regionId(),
                prior.tenantRegionTag(),
                prior.canonicalRegionId(),
                prior.lifecycleEpoch(),
                prior.lifecycleRowVersion(),
                prior.captureId(),
                prior.lifecycleRequest().canonicalBytes(),
                prior.graphSha256(),
                prior.preparationInputDigest(),
                prior.regionEpoch(),
                prior.executorFence().longValueExact(),
                prior.leaseTokenCorrelation(),
                prior.ownerService(),
                prior.ownerInstanceId(),
                prior.paused(),
                prior.lastCommittedTickId(),
                prior.lastCommittedTickBatchId());
        if (installed == null) throw new IllegalStateException("Expected exact prior region owner");
        var result = CanonicalGameplayRegionRuntimeStatusRepository.toStatus(installed);
        connection.commit();
        return result;
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException(failure);
      }
    }

    String originalImage() {
      return sql.fetch(
              "SELECT to_jsonb(e)::text FROM game_session_original_new_capacity_execution e ORDER"
                  + " BY execution_digest")
          .getValues(0, String.class)
          .toString();
    }

    String transferImage(UUID id) {
      return sql.fetchSingle(
              "SELECT to_jsonb(t)::text FROM game_session_region_owner_transfer t WHERE"
                  + " transfer_id=?",
              id)
          .get(0, String.class);
    }

    String itemImage(UUID id) {
      return sql.fetch(
              "SELECT to_jsonb(i)::text FROM game_session_region_owner_transfer_item i WHERE"
                  + " transfer_id=? ORDER BY target_ordinal",
              id)
          .getValues(0, String.class)
          .toString();
    }

    @Override
    public void close() throws Exception {
      // Resources close in reverse order (upstream, fixture, Redis); the first failure is kept
      // and later ones are attached as suppressed.
      try (AutoCloseable redisClose = () -> redis.shutdown(Duration.ZERO, Duration.ofSeconds(2));
          var fixtureClose = fixture;
          var upstreamClose = upstream) {
        // Close only.
      }
    }
  }

  static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  CanonicalGameplayRegionRuntimeStatus installAfterBarrier(
      CanonicalGameplayRegionRuntimeStatus prior,
      String correlation,
      String ownerInstanceId,
      CountDownLatch ready,
      CountDownLatch start)
      throws InterruptedException {
    return installAfterBarrier(repository, prior, correlation, ownerInstanceId, ready, start);
  }

  CanonicalGameplayRegionRuntimeStatus installAfterBarrier(
      CanonicalGameplayRegionRuntimeStatusRepository workerRepository,
      CanonicalGameplayRegionRuntimeStatus prior,
      String correlation,
      String ownerInstanceId,
      CountDownLatch ready,
      CountDownLatch start)
      throws InterruptedException {
    ready.countDown();
    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
    try {
      return workerRepository.installOwner(
          source,
          1L,
          prior,
          correlation,
          "game-session-service",
          ownerInstanceId,
          Instant.parse("2026-10-26T00:00:02Z"));
    } catch (IllegalStateException failure) {
      if (failure.getCause()
          instanceof
          CanonicalGameplayRegionRuntimeStatusRepository.ExistingOwnerReplacementRefused) {
        return null;
      }
      throw failure;
    }
  }

  long fenceSequenceValue() {
    Record row = dsl.fetchOne("SELECT last_value FROM game_session_region_executor_fence_seq");
    assertThat(row).isNotNull();
    Long value = row.get("last_value", Long.class);
    assertThat(value).isPositive();
    return value;
  }

  static CanonicalGameplayRegionRuntimeStatusRepository.Source source(
      UUID gameInstanceId, UUID captureId) {
    var request =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.fromString("77777777-7777-4777-8777-777777777777"),
            "firemud",
            TENANT_ID,
            "test-world",
            gameInstanceId,
            UUID.fromString("88888888-8888-4888-8888-888888888888"),
            "SHARED",
            true,
            "control-plane-request",
            UUID.fromString("99999999-9999-4999-8999-999999999999"),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            "sha256:" + "3".repeat(64));
    return new CanonicalGameplayRegionRuntimeStatusRepository.Source(
        TENANT_ID,
        gameInstanceId,
        CANONICAL_REGION_ID,
        OPERATIONAL_REGION_ID,
        4L,
        12L,
        request,
        captureId,
        GRAPH_DIGEST,
        PREPARATION_DIGEST);
  }

  static CanonicalGameplayRegionRuntimeStatusRepository.Source source(
      CanonicalGameplayRegionRuntimeStatusRepository.Source original,
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    return new CanonicalGameplayRegionRuntimeStatusRepository.Source(
        original.tenantId(),
        original.gameInstanceId(),
        original.canonicalRegionId(),
        original.regionId(),
        original.lifecycleEpoch(),
        original.lifecycleRowVersion(),
        request,
        original.captureId(),
        original.graphSha256(),
        original.preparationInputDigest());
  }

  static WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest(
      WorldCanonicalInstanceLifecycleEvidence.Request original,
      UUID readRequestId,
      String controlPlaneRequestId) {
    return new WorldCanonicalInstanceLifecycleEvidence.Request(
        original.schemaVersion(),
        readRequestId,
        original.targetNamespace(),
        original.canonicalTenantId(),
        original.worldSlug(),
        original.canonicalGameInstanceId(),
        original.playableStateNamespaceId(),
        original.playableStateScope(),
        original.publicProduction(),
        controlPlaneRequestId,
        original.canonicalVersionId(),
        original.expectedDescriptorRequestDigest(),
        original.expectedDescriptorResultDigest(),
        original.expectedReleaseAttestationDigest());
  }
}
