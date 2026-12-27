package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RestoreArgs;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.protocol.CommandType;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayOriginalNewRegionHandoffLeaseDeadlineIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @Test
  void emptyAdvanceCannotCommitOwnerAfterRenewedGrantDeadlineAtFinalSql() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      inventory.commitOriginalNewFinalAdmission(readback);
    }
    var original = regionBinding.installation();
    var wall = new java.util.concurrent.atomic.AtomicLong(CLOCK.millis());
    long started = wall.get();
    long handoffDeadline = started + 5_000L;
    Duration leaseTtl = Duration.ofSeconds(2);
    java.time.Clock time = mock(java.time.Clock.class);
    when(time.millis()).thenAnswer(ignored -> wall.get());
    when(time.instant()).thenAnswer(ignored -> java.time.Instant.ofEpochMilli(wall.get()));
    var insideInstall = new java.util.concurrent.atomic.AtomicBoolean();
    var finalLockReached = new java.util.concurrent.atomic.AtomicBoolean();
    var finalInstallReleased =
        new java.util.concurrent.atomic.AtomicReference<
            java.util.concurrent.CompletableFuture<?>>();
    var installBudget = new java.util.concurrent.atomic.AtomicReference<OperationDeadline>();
    var enclosingCutoff = new java.util.concurrent.atomic.AtomicReference<OperationDeadline>();
    var sampledCutoff = new java.util.concurrent.atomic.AtomicReference<OperationDeadline>();
    var remainingAtRenewal = new java.util.concurrent.atomic.AtomicLong();
    var listener =
        new org.jooq.impl.DefaultExecuteListener() {
          @Override
          public void executeEnd(org.jooq.ExecuteContext context) {
            String statement = context.sql();
            if (insideInstall.get()
                && statement != null
                && statement.contains("game_session_region_runtime_status")
                && statement.contains("FOR UPDATE")
                && finalLockReached.compareAndSet(false, true)) {
              // Hold the final SQL operation at its acquired region row until the real renewal
              // cutoff expires, while the enclosing handoff deadline still has time.
              var cutoff = sampledCutoff.get();
              long remaining;
              while ((remaining = cutoff.remainingNanos()) > 0L
                  && !Thread.currentThread().isInterrupted()) {
                java.util.concurrent.locks.LockSupport.parkNanos(remaining);
              }
            }
          }
        };
    var successorSql =
        org.jooq.impl.DSL.using(fixture.dsl().configuration().deriveAppending(listener));
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(successorSql, time, tags);
    var actualTransfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            successorSql,
            time,
            transferRepository,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture(
                    time, Duration.ofSeconds(10))
                .receiver(transferRepository, tags));
    var transfer = org.mockito.Mockito.spy(actualTransfer);
    org.mockito.Mockito.doAnswer(
            call -> {
              OperationDeadline cutoff = call.getArgument(0);
              assertThat(sampledCutoff.get()).isNotNull();
              assertThat(cutoff).isSameAs(sampledCutoff.get());
              assertThat(cutoff.remainingNanos()).isLessThanOrEqualTo(remainingAtRenewal.get());
              java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, Object>
                  action = call.getArgument(3);
              java.util.function.Function<
                      CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
                  prepareCurrentSourceCheck = call.getArgument(1);
              return actualTransfer.withInstallationStatusRepository(
                  cutoff,
                  budget -> {
                    finalInstallReleased.set(
                        (java.util.concurrent.CompletableFuture<?>)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                budget, "physicallyReleased"));
                    return prepareCurrentSourceCheck.apply(budget);
                  },
                  call.getArgument(2),
                  real -> {
                    var observed = org.mockito.Mockito.spy(real);
                    org.mockito.Mockito.doAnswer(
                            install -> {
                              installBudget.set(cutoff);
                              insideInstall.set(true);
                              try {
                                return install.callRealMethod();
                              } finally {
                                insideInstall.set(false);
                              }
                            })
                        .when(observed)
                        .installOwner(
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.anyLong(),
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.isNull(),
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.isNull());
                    return action.apply(observed);
                  });
            })
        .when(transfer)
        .withInstallationStatusRepository(
            org.mockito.ArgumentMatchers.any(OperationDeadline.class),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
    // Use a grant shorter than the handoff budget to exercise expiry inside the final SQL scope.
    var owner =
        org.mockito.Mockito.spy(
            new CanonicalGameplayRegionLeaseOwner(
                new CanonicalGameplayBindingInventoryRepository(successorSql),
                new CanonicalGameplayRegionRuntimeStatusRepository(successorSql),
                new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog),
                scope -> original.incarnation,
                sources.resolver,
                deadlineTestIdentity("empty-advance-final-sql"),
                leaseTtl,
                time,
                true));
    org.mockito.Mockito.doAnswer(
            call -> {
              enclosingCutoff.set(call.getArgument(0));
              var renewal = (OperationDeadline) call.callRealMethod();
              sampledCutoff.set(renewal);
              remainingAtRenewal.set(renewal.remainingNanos());
              return renewal;
            })
        .when(owner)
        .renewedInstallationDeadline(org.mockito.ArgumentMatchers.any(OperationDeadline.class));
    long originalFenceSequence =
        fixture
            .dsl()
            .fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
            .get(0, Long.class);
    admin.pexpire(ascii(original.grant.key()), 0);
    String renewalSha;
    try (var script =
        getClass()
            .getClassLoader()
            .getResourceAsStream(CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_PATH)) {
      renewalSha =
          java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-1")
                      .digest(java.util.Objects.requireNonNull(script).readAllBytes()));
    }
    var renewalObserved = new AtomicInteger();
    var cutoffAtRenewal = new java.util.concurrent.atomic.AtomicReference<OperationDeadline>();
    var renewalListener =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            if (event.getCommand().getType() == CommandType.EVALSHA
                && event.getCommand().getArgs().toCommandString().contains(renewalSha)
                && renewalObserved.incrementAndGet() == 1) {
              cutoffAtRenewal.set(sampledCutoff.get());
              long delayedUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
              long remaining;
              while ((remaining = delayedUntil - System.nanoTime()) > 0L
                  && !Thread.currentThread().isInterrupted()) {
                java.util.concurrent.locks.LockSupport.parkNanos(remaining);
              }
            }
          }
        };
    ownerClient.addListener(renewalListener);
    try (AutoCloseable drain =
            () -> {
              var released = finalInstallReleased.get();
              if (released != null) released.get(5, TimeUnit.SECONDS);
            };
        AutoCloseable removeListener = () -> ownerClient.removeListener(renewalListener)) {
      assertThatThrownBy(() ->
              owner.installForTransition(
                  null, original.transitionId, original.worldRequest, transfer, handoffDeadline))
          .isInstanceOf(CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class)
          // At the cutoff, either the caller's wait or the SQL thread sees the expiry first.
          .hasStackTraceContaining(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class
                  .getName());
      assertThat(finalLockReached).isTrue();
      assertThat(renewalObserved.get()).isPositive();
      assertThat(cutoffAtRenewal.get())
          .as("the same cutoff already existed when the delayed Redis renewal began")
          .isSameAs(sampledCutoff.get());
      assertThat(installBudget).hasValue(sampledCutoff.get());
      assertThat(sampledCutoff.get().isExpired()).isTrue();
      assertThat(enclosingCutoff.get().isExpired()).isFalse();
      assertThat(finalInstallReleased.get())
          .as("the final SQL scope uses a retained operation budget")
          .isNotNull();
    }
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
                .get(0, Long.class))
        .isEqualTo(originalFenceSequence);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
  }

  private static net.firedevops.firemud.common.runtime.RuntimeIdentity deadlineTestIdentity(
      String instance) {
    return new net.firedevops.firemud.common.runtime.RuntimeIdentity(
        "game-session-service",
        instance,
        "localhost",
        CLOCK.instant(),
        "test",
        "test",
        "controlled-test-image");
  }

  @Test
  void lostDispatchCommitReplyBeforeRedisSendFencesUnknownAndActuallyHandsOff() throws Exception {
    repairAccountMember();
    bridge(false);
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    DriverManagerDataSource raw = new DriverManagerDataSource();
    raw.setDriverClassName("org.postgresql.Driver");
    String jdbcUrl = databaseSettings().url();
    raw.setUrl(
        jdbcUrl
            + (jdbcUrl.contains("?") ? "&" : "?")
            + "currentSchema="
            + schema
            + "&connectTimeout=2&socketTimeout=2");
    raw.setUsername(databaseSettings().username());
    raw.setPassword(databaseSettings().password());
    var stoppedAfterCommit = new java.util.concurrent.atomic.AtomicBoolean();
    var stoppingDataSource =
        new org.springframework.jdbc.datasource.DelegatingDataSource(raw) {
          @Override
          public java.sql.Connection getConnection() throws java.sql.SQLException {
            return failDispatchCommitReplyAfterMarker(
                super.getConnection(), raw, controlledCapacity.digest(), stoppedAfterCommit);
          }
        };
    class RetireableStoppingProvider extends org.jooq.impl.DataSourceConnectionProvider
        implements CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer {
      RetireableStoppingProvider() {
        super(stoppingDataSource);
      }

      @Override
      public void retire(java.sql.Connection connection) throws java.sql.SQLException {
        var driver = connection.unwrap(org.postgresql.jdbc.PgConnection.class);
        driver.abort(Runnable::run);
        if (!driver.isClosed()) {
          throw new java.sql.SQLException("Lost-reply PostgreSQL loan remained open after abort");
        }
      }
    }
    var stoppingDsl =
        org.jooq.impl.DSL.using(
            new org.jooq.impl.DefaultConfiguration()
                .set(org.jooq.SQLDialect.POSTGRES)
                .set(new RetireableStoppingProvider()));
    var stoppingOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            stoppingDsl, ownerClient, catalog, CLOCK, tags);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    authorizeKnownAccountSend(source);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var redisEvalShaSubmissions = new AtomicInteger();
    var redisDispatchCapture =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            if (event.getCommand().getType() == CommandType.EVALSHA) {
              redisEvalShaSubmissions.incrementAndGet();
            }
          }
        };
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var rawTemplate = credential.template();
        var template = rawTemplate.bindCapacityExecution(controlledCapacity)) {
      ownerClient.addListener(redisDispatchCapture);
      try {
        assertThatThrownBy(() ->
                stoppingOwner.authorize(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
            .isInstanceOf(RuntimeException.class);
      } finally {
        ownerClient.removeListener(redisDispatchCapture);
      }
      assertThat(stoppedAfterCommit).isTrue();
      assertThat(redisEvalShaSubmissions)
          .as("captured Redis script submissions before the lost commit reply is resolved")
          .hasValue(0);
      String originalKey = capacityKey(tags.assignmentForTransition(fixture.transitionId()));
      assertThat(admin.type(ascii(originalKey))).isEqualTo("none");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                          + " execution_digest=?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("INSTALL_DISPATCHED");
      assertThatThrownBy(() ->
              capacityOwner()
                  .authorize(
                      source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .isNotInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class)
          .hasMessage("Original NEW capacity execution is indeterminate");
      assertThat(admin.type(ascii(originalKey))).isEqualTo("none");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                          + " execution_digest=?",
                      controlledCapacity.digest())
                  .get(0, String.class))
          .isEqualTo("INSTALL_DISPATCHED");
    }
    var original = regionBinding.installation();
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor = actualTransferHandoff();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(
            admin.hget(
                ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId()))),
                ascii("state")))
        .containsExactly(ascii("FENCED_INDETERMINATE"));
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest=?",
                    controlledCapacity.digest())
                .get(0, String.class))
        .isEqualTo("INSTALL_DISPATCHED");
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void retainedTransferObservationDoesNotWaitOnInventoryClock() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    UUID transferId =
        transfer.advanceWithSuccessorGrant(
            original.source, original.status, deadline(), null, budget -> budget.check());
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    try (var blocker =
        java.sql.DriverManager.getConnection(
            databaseSettings().url(),
            databaseSettings().username(),
            databaseSettings().password())) {
      blocker.setSchema(schema);
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement
            .executeQuery(
                "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                    + " WHERE singleton_id=1 FOR UPDATE")
            .close();
      }
      var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
      var observationStarted = new java.util.concurrent.atomic.AtomicBoolean();
      var observationReleased = new java.util.concurrent.CompletableFuture<Void>();
      // Close in reverse order: undo the blocker, stop the caller, then drain its SQL scope.
      try (AutoCloseable drain =
              () -> {
                if (observationStarted.get()) observationReleased.get(5, TimeUnit.SECONDS);
              };
          AutoCloseable shutdown =
              () -> {
                worker.shutdownNow();
                assertThat(worker.awaitTermination(5, TimeUnit.SECONDS))
                    .as("bounded SQL observation caller termination")
                    .isTrue();
              }) {
        var pending =
            worker.submit(() -> {
              long observationDeadline = deadline();
              observationStarted.set(true);
              return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                  CLOCK,
                  observationDeadline,
                  budget ->
                      repository.withinAdmitted(
                          budget,
                          admitted ->
                              receiver.observeForRegionOwnerTransfer(transferId, 0, admitted)),
                  () -> observationReleased.complete(null));
            });
        try (AutoCloseable cancel = () -> pending.cancel(true);
            AutoCloseable rollback = blocker::rollback) {
          var observation = pending.get(5, java.util.concurrent.TimeUnit.SECONDS);
          assertThat(observation.regionOwnerTransferContext().controlState()).isEqualTo("FROZEN");
        }
      }
    }
  }

  @Test
  void contenderAcquireUsesBoundedInitialTtlWhileOrdinaryRenewKeepsConfiguredTtl()
      throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var leases = new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog);
    var identity =
        new net.firedevops.firemud.common.runtime.RuntimeIdentity(
            "game-session-service",
            "bounded-contender",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "controlled-test-image");
    byte[] key = ascii(original.grant.key());
    assertThat(admin.pexpire(key, 0)).isTrue();
    byte[] acquireScript;
    try (InputStream input =
        getClass()
            .getClassLoader()
            .getResourceAsStream(
                CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_PATH)) {
      assertThat(input).isNotNull();
      acquireScript = input.readAllBytes();
    }
    byte[][] keys = {
      key,
      ascii(
          CanonicalGameplayRegionRedisKeys.meta(
              original.source.tenantId(),
              original.source.gameInstanceId(),
              original.source.regionId()))
    };
    byte[] token = ascii(UUID.randomUUID().toString());
    byte[][] arguments = {
      ascii("gs_region_lease/v2"),
      token,
      ascii(Long.toString(original.status.regionEpoch())),
      ascii("30000"),
      ascii("1")
    };
    Long refused = admin.eval(acquireScript, ScriptOutputType.INTEGER, keys, arguments);
    assertThat(refused).isZero();
    assertThat(admin.type(key)).isEqualTo("none");

    // Bypass the Java client's own TTL cap to exercise the Redis deadline independently.
    long redisNow =
        admin.eval(
            "local now = redis.call('TIME'); return now[1] * 1000 + math.floor(now[2] / 1000)",
            ScriptOutputType.INTEGER);
    long deadline = redisNow + 5_000L;
    arguments[4] = ascii(Long.toString(deadline));
    Long acquired = admin.eval(acquireScript, ScriptOutputType.INTEGER, keys, arguments);
    assertThat(acquired).isEqualTo(1L);
    long expiry = admin.pexpiretime(key);
    assertThat(expiry).isGreaterThan(redisNow).isLessThanOrEqualTo(deadline);

    arguments[4] = ascii("1");
    Long replayed = admin.eval(acquireScript, ScriptOutputType.INTEGER, keys, arguments);
    assertThat(replayed).isEqualTo(2L);
    assertThat(admin.get(key)).containsExactly(token);
    assertThat(admin.pexpiretime(key)).isEqualTo(expiry);
    assertThat(admin.pexpire(key, 0)).isTrue();

    var grant =
        leases
            .forHandoffDeadline(CLOCK, CLOCK.millis() + 5_000L)
            .acquire(
                original.source, original.status.regionEpoch(), Duration.ofSeconds(30), identity);
    assertThat(admin.pttl(key)).isPositive().isLessThanOrEqualTo(5_000L);
    leases.renew(grant, Duration.ofSeconds(30));
    assertThat(admin.pttl(key)).isGreaterThan(5_000L).isLessThanOrEqualTo(30_000L);
  }

  @Test
  void contenderCannotFreezeRenewingOwnerAndExpiredLeaseStillTransfers() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var leases = new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog);
    String rows = sqlImage();
    String key = capacityKey(tags.assignmentForTransition(fixture.transitionId()));
    for (int attempt = 0; attempt < 2; attempt++) {
      leases.renew(original.grant, Duration.ofSeconds(30));
      // The image includes the lease's absolute expiry, which each renewal moves.
      Map<String, String> physical = physicalImage();
      assertThatThrownBy(this::actualTransferHandoff).isInstanceOf(IllegalStateException.class);
      leases.requireCurrent(original.grant);
      assertThat(sqlImage()).isEqualTo(rows);
      assertThat(physicalImage()).isEqualTo(physical);
      assertThat(admin.hget(ascii(key), ascii("state"))).containsExactly(ascii("AUTHORIZED"));
      assertThat(
              fixture
                  .dsl()
                  .fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
          .isZero();
    }
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor = actualTransferHandoff();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(admin.hget(ascii(key), ascii("state")))
        .containsExactly(ascii("FENCED_INDETERMINATE"));
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT state FROM game_session_region_owner_transfer")
                .get(0, String.class))
        .isEqualTo("COMPLETED");
  }

  @Test
  void freezeCommitRefusesWhenSuccessorGrantCheckLosesAuthority() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    var grantChecks = new java.util.concurrent.atomic.AtomicInteger();
    String beforeSql = sqlImage();
    var beforeRedis = physicalImage();

    assertThatThrownBy(() ->
            transfer.advanceWithSuccessorGrant(
                original.source,
                original.status,
                deadline(),
                null,
                budget -> {
                  budget.check();
                  if (grantChecks.incrementAndGet() == 2) {
                    throw new IllegalStateException(
                        "Controlled successor grant refusal at freeze commit");
                  }
                }))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage("Controlled successor grant refusal at freeze commit");

    assertThat(grantChecks).hasValue(2);
    assertThat(sqlImage()).isEqualTo(beforeSql);
    assertThat(physicalImage()).isEqualTo(beforeRedis);
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
  }

  @Test
  void blockedTransferPreinstallRegionStatusReadKeepsCurrentOwner() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            CanonicalGameplayRegionOwnerCompositionFixture::controlledStableIncarnation,
            sources.resolver,
            deadlineTestIdentity("final-owner-handoff"),
            Duration.ofSeconds(30),
            CLOCK);
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    var workers = Executors.newVirtualThreadPerTaskExecutor();
    try (var context = Context.ROOT.withCancellation();
        var lock =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password())) {
      lock.setSchema(schema);
      lock.setAutoCommit(false);
      try {
        lockTable(lock, "game_session_region_runtime_status");
        var verificationCutoff = new java.util.concurrent.CompletableFuture<Deadline>();
        var handoff =
            workers.submit(
                context.wrap(() -> {
                  Deadline started = Deadline.after(0L, TimeUnit.NANOSECONDS);
                  long handoffDeadline = deadline();
                  verificationCutoff.complete(started.offset(5_750, TimeUnit.MILLISECONDS));
                  assertThatThrownBy(() ->
                          successor.installForTransition(
                              null,
                              original.transitionId,
                              original.worldRequest,
                              transfer,
                              handoffDeadline))
                      .isInstanceOf(IllegalStateException.class);
                  return Deadline.after(0L, TimeUnit.NANOSECONDS);
                }));
        String table = "game_session_region_runtime_status";
        int blockedPid = awaitBlockedQuery(backendPid(lock), table, handoff, 2_000);
        assertThat(blockedPid).as("handoff reached the blocked region status read").isPositive();
        Deadline cutoff = verificationCutoff.get(1, TimeUnit.SECONDS);
        awaitBackendReadStopped(blockedPid, table, cutoff);
        assertThat(handoff.get(7, TimeUnit.SECONDS))
            .as("five-second handoff cap plus 750 ms scheduling allowance")
            .isLessThanOrEqualTo(cutoff);
      } finally {
        releaseLockAndDrainHandoff(lock, context, workers);
      }
    } finally {
      workers.shutdownNow();
    }

    var current =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .find(original.source)
            .orElseThrow();
    assertThat(current.executorFence()).isEqualTo(original.status.executorFence());
    assertThat(current.ownerInstanceId()).isEqualTo(original.status.ownerInstanceId());
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
  }

  @Test
  void resumedTransferRefusesNewApplyWhenSuccessorGrantExpiresBeforeClaim() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var leaseKey = ascii(original.grant.key());
    var grantExpired = new java.util.concurrent.atomic.AtomicBoolean();
    var scopedSql =
        org.jooq.impl.DSL.using(
            fixture
                .dsl()
                .configuration()
                .derive(
                    new org.jooq.impl.DefaultExecuteListener() {
                      @Override
                      public void executeEnd(org.jooq.ExecuteContext context) {
                        String sql = context.sql();
                        if (sql != null && sql.contains(" SET fence_prepare_seal=")) {
                          grantExpired.set(Boolean.TRUE.equals(admin.pexpire(leaseKey, 0L)));
                        }
                      }
                    }));
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(scopedSql, CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            scopedSql, CLOCK, repository, capacityOwner(), receiver);
    var transferId =
        repository.within(
            deadline(), ignored -> repository.begin(original.source, original.status));
    assertThat(transferId).isNotNull();
    assertThat(admin.pexpire(leaseKey, 0L)).isTrue();
    var capacityKey = ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId())));
    byte[] before = admin.dump(capacityKey);

    assertThatThrownBy(() ->
            CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                fixture.dsl(),
                ownerClient,
                ownerUri,
                catalog,
                original,
                sources.resolver,
                transfer,
                deadline()))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining("CanonicalGameplayRegionLeaseRedisOwner.requireCurrent");

    assertThat(grantExpired).isTrue();
    var retained =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT fence_prepare_seal, fence_apply_issued"
                    + " FROM game_session_region_owner_transfer_item WHERE transfer_id=?",
                transferId);
    assertThat(retained.get("fence_prepare_seal", UUID.class)).isNotNull();
    assertThat(retained.get("fence_apply_issued", Boolean.class)).isFalse();
    assertThat(admin.dump(capacityKey)).containsExactly(before);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
  }

  @Test
  void retainedTransferFenceLossCannotBeReinstalledOrQualifyHandoff() throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    transfer.advanceWithSuccessorGrant(
        original.source, original.status, deadline(), null, budget -> budget.check());
    String key = capacityKey(tags.assignmentForTransition(fixture.transitionId()));
    admin.del(ascii(key));
    String retained = sqlImage();
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                fixture.dsl(),
                ownerClient,
                ownerUri,
                catalog,
                original,
                sources.resolver,
                transfer,
                deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(admin.type(ascii(key))).isEqualTo("none");
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
                .find(original.source)
                .orElseThrow()
                .executorFence())
        .isEqualTo(original.status.executorFence());
  }

  @Test
  void retainedTransferFenceWithTtlCannotQualifyNativeHandoff() throws Exception {
    retainedTransferTamperBlocks("ttl");
  }

  @Test
  void retainedTransferFenceWrongTypeCannotQualifyNativeHandoff() throws Exception {
    retainedTransferTamperBlocks("type");
  }

  @Test
  void retainedTransferFenceChangedEnvelopeCannotQualifyNativeHandoff() throws Exception {
    retainedTransferTamperBlocks("binding");
  }

  @Test
  void chargedTransferRefusesAnOlderRestoredRedisExecutionAtCapacity() throws Exception {
    retainedTransferTamperBlocks("restored-authorization");
  }

  @Test
  void correctlySignedDifferentStorageGenerationCannotAdoptRetainedTransferReceipts()
      throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var attestor = new CanonicalGameplayControlledRegionTransferObservationFixture();
    var originalTransfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), attestor.receiver(repository, tags));
    originalTransfer.advanceWithSuccessorGrant(
        original.source, original.status, deadline(), null, budget -> budget.check());
    String retained = sqlImage();
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    byte[] fenceKey = ascii(capacityKey(assignment));
    byte[] receiptKey =
        ascii(
            CanonicalGameplaySessionRedisKeys.capacityTransferReceipt(
                assignment.tenantGameplayTag(), controlledCapacity.request().admissionAttemptId()));
    byte[] fenceBefore =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, fenceKey);
    byte[] receiptBefore =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, receiptKey);
    var changed =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            repository,
            capacityOwner(),
            attestor.receiver(repository, tags, "storage-2"));
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                fixture.dsl(),
                ownerClient,
                ownerUri,
                catalog,
                original,
                sources.resolver,
                changed,
                deadline()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(
            CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, fenceKey))
        .containsExactly(fenceBefore);
    assertThat(
            CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, receiptKey))
        .containsExactly(receiptBefore);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
                .find(original.source)
                .orElseThrow()
                .executorFence())
        .isEqualTo(original.status.executorFence());
  }

  @Test
  void ordinaryProvisionalHandoffWithoutCapacityExecutionNeedsNoFinalAcknowledgements()
      throws Exception {
    regionBinding =
        CanonicalGameplayRegionOwnerCompositionFixture.installExistingOriginalCandidate(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            fixture.transitionId(),
            sources.request,
            sources.resolver,
            sources.entity);
    var original = regionBinding.installation();
    var before = inventory.readProvisionalCasEvidence(fixture.transitionId());
    assertThat(before.candidate().accountIndexState())
        .isEqualTo(
            net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry
                .IndexState.REPAIR_REQUIRED);
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                .get(0, Long.class))
        .isZero();

    admin.pexpire(ascii(original.grant.key()), 0);
    var successor = actualTransferHandoff();

    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(inventory.readProvisionalCasEvidence(fixture.transitionId())).isEqualTo(before);
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT count(*) FROM game_session_region_owner_transfer")
                .get(0, Long.class))
        .isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
              .class,
      names = {"PLACEMENT", "LIFECYCLE"})
  void stalledWorldReadCannotOutliveHandoffDeadline(
      CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
          stalledRead)
      throws Exception {
    repairAccountMember();
    bridge();
    var original = regionBinding.installation();
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(transferRepository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, transferRepository, capacityOwner(), receiver);
    var regionLeaseKey = ascii(original.grant.key());
    assertThat(admin.pexpire(regionLeaseKey, 0)).isTrue();
    assertThat(admin.get(regionLeaseKey)).isNull();
    String beforeSql = sqlImage();
    Map<String, String> beforeRedis = physicalImage();
    sources.withholdWorldRead = stalledRead;
    var originalCutoff = Deadline.after(1_500, TimeUnit.MILLISECONDS);
    long handoffDeadline = CLOCK.millis() + 5_000L;
    var watchdog = Deadline.after(3500, TimeUnit.MILLISECONDS);
    // Spend part of the original budget before dispatch to distinguish a reset from propagation.
    Thread.sleep(Duration.ofMillis(150));
    var workers = Executors.newVirtualThreadPerTaskExecutor();
    var callerReturned = new java.util.concurrent.atomic.AtomicReference<Deadline>();
    try (var deadlineScheduler = Executors.newSingleThreadScheduledExecutor();
        var context = Context.ROOT.withDeadline(originalCutoff, deadlineScheduler)) {
      var handoff =
          workers.submit(
              context.wrap(() -> {
                try {
                  return CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                      fixture.dsl(),
                      ownerClient,
                      ownerUri,
                      catalog,
                      original,
                      sources.resolver,
                      transfer,
                      handoffDeadline);
                } finally {
                  callerReturned.set(Deadline.after(0, TimeUnit.NANOSECONDS));
                }
              }));
      try {
        assertThatThrownBy(() ->
                handoff.get(watchdog.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS))
            .as("handoff reports the World RPC deadline before the independent watchdog expires")
            .isInstanceOf(ExecutionException.class)
            .cause()
            .isInstanceOfSatisfying(
                io.grpc.StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(io.grpc.Status.Code.DEADLINE_EXCEEDED));
      } finally {
        context.cancel(null);
        handoff.cancel(true);
        workers.shutdownNow();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS))
            .as("handoff caller exits before fixture teardown")
            .isTrue();
      }
    }
    assertThat(sources.withheldReadEntered.getCount()).isZero();
    assertThat(callerReturned.get())
        .as("handoff caller returns by the original cutoff plus scheduling allowance")
        .isNotNull()
        .isLessThanOrEqualTo(originalCutoff.offset(250, TimeUnit.MILLISECONDS));
    assertThat(sources.dispatchedWorldReadDeadline)
        .as("outgoing World RPC inherits the caller's monotonic cutoff")
        .isEqualTo(originalCutoff);
    assertThat(sqlImage()).isEqualTo(beforeSql);
    assertThat(physicalImage()).isEqualTo(beforeRedis);
    assertThat(admin.get(regionLeaseKey)).isNull();
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
  void blockedCommittedSelectionOrPreInstallRevalidationCannotOutliveHandoffDeadline(
      int blockedRead) throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var ignored =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      // Leave positive SQL retention to the actual transfer, as in the crash-window test.
    }
    var original = regionBinding.installation();
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(transferRepository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, transferRepository, capacityOwner(), receiver);
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    var selected = new CountDownLatch(1);
    var locked = new CountDownLatch(1);
    var completed = new CountDownLatch(1);
    var reads = new AtomicInteger();
    var inventoryMonotonicCutoff = new java.util.concurrent.atomic.AtomicReference<Deadline>();
    var workers = Executors.newVirtualThreadPerTaskExecutor();
    try (var deadlineScheduler = Executors.newSingleThreadScheduledExecutor();
        var context = Context.ROOT.withCancellation();
        var lock =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password())) {
      lock.setSchema(schema);
      lock.setAutoCommit(false);
      var observer =
          new org.jooq.impl.DefaultExecuteListener() {
            private org.jooq.ExecuteContext blockedStatement;

            @Override
            public void executeStart(org.jooq.ExecuteContext context) {
              String sql = context.sql();
              if (sql == null
                  || !sql.contains("game_session_canonical_binding_inventory_clock")
                  || sql.contains("FOR UPDATE")) return;
              // This provider is only for successor inventory/status reads. Wait until the
              // independently composed transfer has retained the positive winner.
              String status =
                  fixture
                      .dsl()
                      .fetchSingle(
                          "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                              + " execution_digest=?",
                          controlledCapacity.digest())
                      .get(0, String.class);
              if (!"COMMITTED".equals(status) || reads.incrementAndGet() != blockedRead) return;
              blockedStatement = context;
              selected.countDown();
              try {
                if (!locked.await(2, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("Timed out setting up the fixture table lock");
                }
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
              }
            }

            @Override
            public void exception(org.jooq.ExecuteContext context) {
              if (blockedStatement == context) completed.countDown();
            }

            @Override
            public void executeEnd(org.jooq.ExecuteContext context) {
              if (blockedStatement == context) completed.countDown();
            }
          };
      var successorSql =
          org.jooq.impl.DSL.using(
              fixture
                  .dsl()
                  .configuration()
                  .derive(new org.jooq.impl.DefaultExecuteListenerProvider(observer)));
      var successorInventory =
          org.mockito.Mockito.spy(new CanonicalGameplayBindingInventoryRepository(successorSql));
      org.mockito.Mockito.doAnswer(
              invocation -> {
                var operation = invocation.getArgument(1, OperationDeadline.class);
                inventoryMonotonicCutoff.set(operation.toGrpcDeadline());
                return invocation.callRealMethod();
              })
          .when(successorInventory)
          .withinTransferRead(
              org.mockito.ArgumentMatchers.any(java.time.Clock.class),
              org.mockito.ArgumentMatchers.any(OperationDeadline.class),
              org.mockito.ArgumentMatchers.any());
      var successor =
          new CanonicalGameplayRegionLeaseOwner(
              successorInventory,
              new CanonicalGameplayRegionRuntimeStatusRepository(successorSql),
              new CanonicalGameplayRegionLeaseRedisOwner(ownerClient, ownerUri, catalog),
              CanonicalGameplayRegionOwnerCompositionFixture::controlledStableIncarnation,
              sources.resolver,
              deadlineTestIdentity("final-owner-handoff"),
              Duration.ofSeconds(30),
              CLOCK,
              true);
      admin.pexpire(ascii(original.grant.key()), 0);
      var originalMonotonicCutoff = Deadline.after(4_000, TimeUnit.MILLISECONDS);
      try (var handoffContext = context.withDeadline(originalMonotonicCutoff, deadlineScheduler)) {
        var handoff =
            workers.submit(
                handoffContext.wrap(() -> {
                  long handoffDeadline = CLOCK.millis() + 8_000L;
                  assertThatThrownBy(() ->
                          successor.installForTransition(
                              null,
                              original.transitionId,
                              original.worldRequest,
                              transfer,
                              handoffDeadline))
                      .isInstanceOf(IllegalStateException.class);
                  return Deadline.after(0, TimeUnit.NANOSECONDS);
                }));
        assertThat(selected.await(4, TimeUnit.SECONDS))
            .as("handoff reached the selected committed inventory statement")
            .isTrue();
        // A table lock can stall a non-locking snapshot read.
        lockTable(lock, "game_session_canonical_binding_inventory_clock");
        int blockerPid = backendPid(lock);
        locked.countDown();
        int blockedBackendPid =
            awaitBlockedQuery(
                blockerPid, "game_session_canonical_binding_inventory_clock", handoff, 2_000);
        assertThat(blockedBackendPid)
            .as("PostgreSQL returned the PID of the selected blocked inventory read")
            .isPositive();
        assertThat(inventoryMonotonicCutoff.get())
            .as("the blocked SQL read inherits the caller's monotonic cutoff")
            .isEqualTo(originalMonotonicCutoff);
        awaitBackendReadStopped(
            blockedBackendPid,
            "game_session_canonical_binding_inventory_clock",
            originalMonotonicCutoff.offset(650, TimeUnit.MILLISECONDS));
        assertThat(handoff.get(6, TimeUnit.SECONDS))
            .as("caller returns by the original handoff cutoff plus scheduling allowance")
            .isLessThanOrEqualTo(originalMonotonicCutoff.offset(650, TimeUnit.MILLISECONDS));
        assertThat(completed.await(2, TimeUnit.SECONDS))
            .as("the JDBC statement exits while the table remains locked")
            .isTrue();
      } finally {
        locked.countDown();
        try {
          releaseLockAndDrainHandoff(lock, context, workers);
        } finally {
          if (selected.getCount() == 0) {
            assertThat(completed.await(2, TimeUnit.SECONDS))
                .as("blocked inventory statement exits before fixture teardown")
                .isTrue();
          }
        }
      }
    } finally {
      workers.shutdownNow();
    }
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT executor_fence FROM game_session_region_runtime_status")
                .get(0, BigInteger.class))
        .isEqualTo(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT state FROM game_session_region_owner_transfer")
                .get(0, String.class))
        .isEqualTo("FROZEN");
  }

  private static void lockTable(java.sql.Connection lock, String table)
      throws java.sql.SQLException {
    try (var statement = lock.createStatement()) {
      statement.setQueryTimeout(2);
      statement.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
    }
  }

  private static int backendPid(java.sql.Connection connection) throws java.sql.SQLException {
    try (var statement = connection.createStatement()) {
      statement.setQueryTimeout(2);
      try (var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  private int awaitBlockedQuery(int blockerPid, String table, Future<?> handoff, long waitMillis)
      throws Exception {
    long stopAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
    var observation =
        new java.util.concurrent.FutureTask<Integer>(() -> {
          try (var connection = openObserverConnection();
              var probe =
                  connection.prepareStatement(
                      "SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                          + " AND pid <> pg_backend_pid() AND ? = ANY(pg_blocking_pids(pid))"
                          + " AND position(? in query) > 0 LIMIT 1")) {
            probe.setQueryTimeout(1);
            probe.setInt(1, blockerPid);
            probe.setString(2, table);
            while (System.nanoTime() < stopAt && !handoff.isDone()) {
              try (var rows = probe.executeQuery()) {
                if (rows.next()) return rows.getInt(1);
              }
              Thread.sleep(10);
            }
            return -1;
          }
        });
    Thread.ofVirtual().start(observation);
    try {
      return observation.get(Math.max(0, stopAt - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (java.util.concurrent.TimeoutException expired) {
      return -1;
    } finally {
      observation.cancel(true);
    }
  }

  private void awaitBackendReadStopped(int pid, String table, Deadline cutoff) {
    long remaining = cutoff.timeRemaining(TimeUnit.NANOSECONDS);
    assertThat(remaining)
        .as("remaining time to prove PostgreSQL stopped the blocked read")
        .isPositive();
    org.awaitility.Awaitility.await()
        .alias("PostgreSQL stopped the exact blocked read by the shared handoff cutoff")
        .pollDelay(Duration.ZERO)
        .pollInterval(Duration.ofMillis(10))
        .atMost(Duration.ofNanos(remaining))
        .until(() -> !cutoff.isExpired() && !isReadActive(pid, table) && !cutoff.isExpired());
  }

  private boolean isReadActive(int pid, String table) throws Exception {
    try (var connection = openObserverConnection();
        var probe =
            connection.prepareStatement(
                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE pid=? AND state='active'"
                    + " AND position(? in query) > 0)")) {
      probe.setQueryTimeout(1);
      probe.setInt(1, pid);
      probe.setString(2, table);
      try (var rows = probe.executeQuery()) {
        rows.next();
        return rows.getBoolean(1);
      }
    }
  }

  private java.sql.Connection openObserverConnection() throws java.sql.SQLException {
    var properties = new java.util.Properties();
    properties.setProperty("user", databaseSettings().username());
    properties.setProperty("password", databaseSettings().password());
    properties.setProperty("connectTimeout", "1");
    properties.setProperty("loginTimeout", "1");
    properties.setProperty("socketTimeout", "1");
    return java.sql.DriverManager.getConnection(databaseSettings().url(), properties);
  }

  private static void releaseLockAndDrainHandoff(
      java.sql.Connection lock,
      Context.CancellableContext context,
      java.util.concurrent.ExecutorService workers)
      throws Exception {
    try {
      lock.rollback();
    } finally {
      context.cancel(null);
      workers.shutdownNow();
      assertThat(workers.awaitTermination(5, TimeUnit.SECONDS))
          .as("handoff caller exits before fixture teardown")
          .isTrue();
    }
  }

  @Test
  void committedHashWithoutCompletePositiveServingProofStillBlocksActualTransfer()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var ignored =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source,
                    template,
                    controlledAccountOpen(),
                    issuerOpen(),
                    controlledCapacity,
                    deadline())) {
      admin.del(ascii(installation.sessionKey()));
    }
    var original = regionBinding.installation();
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThatThrownBy(this::actualTransferHandoff).isInstanceOf(IllegalStateException.class);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
                .find(original.source)
                .orElseThrow()
                .executorFence())
        .isEqualTo(original.status.executorFence());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                        + " execution_digest=?",
                    controlledCapacity.digest())
                .get(0, String.class))
        .isEqualTo("AUTHORIZED");
    assertThat(
            admin.hget(
                ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId()))),
                ascii("state")))
        .containsExactly(ascii("COMMITTED"));
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void delayedActualPredecessorInstallRefusesAfterNativeHandoffWithinOriginalDeadline()
      throws Exception {
    delayedPredecessorAfterHandoff(true);
  }

  @Test
  void delayedActualPredecessorFinalRefusesAfterNativeHandoffWithinOriginalDeadline()
      throws Exception {
    delayedPredecessorAfterHandoff(false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void accountSendClaimRequiresTheCurrentSelectedOwner(boolean replaceOwner) throws Exception {
    repairAccountMember();
    bridge(false);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var request = controlledCapacity.request();
    var selected =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
            controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence());
    String readState =
        "SELECT account_send_state FROM game_session_capacity_evidence_charge"
            + " WHERE admission_attempt_id=?";
    assertThat(
            fixture.dsl().fetchSingle(readState, request.admissionAttemptId()).get(0, String.class))
        .isEqualTo("UNCLAIMED");
    if (replaceOwner) {
      admin.pexpire(ascii(regionBinding.installation().grant.key()), 0);
      var successor = actualTransferHandoff().status;
      assertThat(successor.executorFence().longValueExact()).isGreaterThan(selected.fence());
    }

    String rows = sqlImage();
    var physical = physicalImage();
    if (replaceOwner) {
      assertThatThrownBy(
              () -> capacityOwner().authorizeAccountSend(source, request, selected, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity execution is indeterminate");
      assertThat(sqlImage()).isEqualTo(rows);
    } else {
      assertThat(capacityOwner().authorizeAccountSend(source, request, selected, deadline()))
          .isEqualTo(SendDisposition.AUTHORIZE_NEW);
    }
    assertThat(
            fixture.dsl().fetchSingle(readState, request.admissionAttemptId()).get(0, String.class))
        .isEqualTo(replaceOwner ? "UNCLAIMED" : "MAY_HAVE_SENT");
    assertThat(physicalImage()).isEqualTo(physical);
  }

  @Test
  void unresolvedOriginalExecutionBlocksOwnerMovementUntilExactClosure() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    admin.pexpire(ascii(regionBinding.installation().grant.key()), 0);
    String rows = sqlImage();
    var physical = physicalImage();
    assertThatThrownBy(() ->
            regionBinding
                .owner()
                .revalidateOriginalNewFinalBinding(regionBinding.installation(), source))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> replaceRegionOwner("successor-before-closure"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> probeGuardedReplacement("sql-custody-before-closure"))
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("Region owner replacement lacks exact transfer custody");
            });
    // The positive continuation cannot turn an unexecuted/missing final result into proof.
    assertThatThrownBy(() ->
            capacityOwner()
                .retainCommittedBeforeCleanup(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
    capacityOwner()
        .closeOriginalAttempt(controlledCapacity.request(), controlledCapacity.reservation());
    var original = regionBinding.installation();
    probeGuardedReplacement("sql-custody-after-closure");
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl()).find(original.source))
        .contains(original.status);
    var successor = actualTransferHandoff().status;
    assertThat(successor.executorFence().longValueExact())
        .isGreaterThan(controlledCapacity.selectedOwnerFence());
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .disposition())
        .isEqualTo("NOT_EXECUTED_AFTER_AUTHORIZATION");
  }

  private void retainedTransferTamperBlocks(String fault) throws Exception {
    repairAccountMember();
    bridge(true, 1, 1_048_576L);
    var original = regionBinding.installation();
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    byte[] key = ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId())));
    byte[] beforeFence = admin.dump(key);
    transfer.advanceWithSuccessorGrant(
        original.source, original.status, deadline(), null, budget -> budget.check());
    assertThat(admin.type(key)).isEqualTo("hash");
    assertThat(admin.pttl(key)).isEqualTo(-1L);
    assertThat(admin.hget(key, ascii("state"))).containsExactly(ascii("FENCED_INDETERMINATE"));
    if (fault.equals("ttl")) {
      assertThat(admin.pexpire(key, 10000)).isTrue();
      assertThat(admin.pttl(key)).isPositive();
    } else if (fault.equals("type")) {
      byte[][] keysToDelete = {key};
      assertThat(admin.del(keysToDelete)).isOne();
      admin.set(key, ascii("wrong-type"));
      assertThat(admin.type(key)).isEqualTo("string");
    } else if (fault.equals("restored-authorization")) {
      assertThat(beforeFence).isNotNull();
      admin.restore(key, beforeFence, RestoreArgs.Builder.ttl(0L).replace());
      assertThat(admin.hget(key, ascii("state"))).containsExactly(ascii("AUTHORIZED"));
    } else {
      var binding = ascii("binding");
      assertThat(admin.hget(key, binding)).isNotEmpty().isNotEqualTo(ascii("{}"));
      admin.hset(key, binding, ascii("{}"));
      assertThat(admin.hget(key, binding)).containsExactly(ascii("{}"));
    }
    byte[] physical =
        CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key);
    String retained = sqlImage();
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                fixture.dsl(),
                ownerClient,
                ownerUri,
                catalog,
                original,
                sources.resolver,
                transfer,
                deadline()))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining(
            "CanonicalGameplayOriginalNewCapacityExecutionOwner.readTransferFence");
    assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
        .containsExactly(physical);
    assertThat(sqlImage()).isEqualTo(retained);
    assertThat(
            new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
                .find(original.source)
                .orElseThrow()
                .executorFence())
        .isEqualTo(original.status.executorFence());
  }

  private void delayedPredecessorAfterHandoff(boolean installAction) throws Exception {
    repairAccountMember();
    bridge(!installAction);
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    if (installAction) authorizeKnownAccountSend(source);
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(), CLOCK, repository, capacityOwner(), receiver);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var redisReply = new java.util.concurrent.CompletableFuture<Long>();
    var dispatchedAt = new java.util.concurrent.atomic.AtomicLong();
    String action = installAction ? "INSTALL" : "FINAL";
    RedisClient delayed = mock(RedisClient.class);
    when(delayed.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(ignored ->
            delayedConnection(
                ownerClient.connect(ByteArrayCodec.INSTANCE),
                action,
                entered,
                release,
                cancelled,
                calls,
                redisReply,
                dispatchedAt));
    var worker = Executors.newVirtualThreadPerTaskExecutor();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var raw = credential.template();
        var template = raw.bindCapacityExecution(controlledCapacity);
        AutoCloseable stopWorker =
            () -> {
              worker.shutdownNow();
              assertThat(worker.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
            }) {
      var account = controlledAccountOpen();
      var issuer = issuerOpen();
      long frozenDeadline = CLOCK.millis() + 5000L;
      var old =
          worker.submit(() -> {
            if (installAction) {
              new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                      fixture.dsl(), delayed, catalog, CLOCK, tags)
                  .authorize(source, template, account, issuer, controlledCapacity, frozenDeadline);
            } else {
              var owner =
                  new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      delayed,
                      catalog,
                      CLOCK,
                      tags,
                      () -> delayed.connect(ByteArrayCodec.INSTANCE),
                      () -> frozenDeadline - CLOCK.millis(),
                      java.util.concurrent.CompletableFuture::join);
              try (var ignored =
                  owner.finalizeOriginalNewOnce(
                      source, template, account, issuer, controlledCapacity, frozenDeadline)) {
                throw new AssertionError("Delayed old FINAL must not produce an admission receipt");
              }
            }
          });
      try {
        assertThat(entered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var original = regionBinding.installation();
        admin.pexpire(ascii(original.grant.key()), 0);
        var successor =
            CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
                fixture.dsl(),
                ownerClient,
                ownerUri,
                catalog,
                original,
                sources.resolver,
                transfer,
                frozenDeadline);
        assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
        assertThat(CLOCK.millis()).isLessThan(frozenDeadline);
        var fencedPhysical = physicalImage();
        var successorLeaseKey = ascii(successor.grant.key());
        var successorLeaseToken = admin.get(successorLeaseKey);
        assertThat(successorLeaseToken).isNotEmpty();
        long successorLeaseExpiry = admin.pexpiretime(successorLeaseKey);
        assertThat(successorLeaseExpiry).isGreaterThan(CLOCK.millis());
        release.countDown();
        assertThat(redisReply.get(2, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(-1L);
        assertThat(dispatchedAt.get()).isPositive().isLessThan(frozenDeadline);
        assertThat(CLOCK.millis()).isLessThan(frozenDeadline);
        assertThatThrownBy(() -> old.get(2, java.util.concurrent.TimeUnit.SECONDS))
            .isInstanceOf(java.util.concurrent.ExecutionException.class)
            .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls.get()).isOne();
        assertThat(physicalImage()).isEqualTo(fencedPhysical);
        assertThat(admin.get(successorLeaseKey)).containsExactly(successorLeaseToken);
        assertThat(admin.pexpiretime(successorLeaseKey)).isEqualTo(successorLeaseExpiry);
        assertThat(admin.get(ascii(installation.sessionKey())))
            .containsExactly(source.candidate().canonicalBytes());
        assertThat(
                admin.hget(
                    ascii(capacityKey(tags.assignmentForTransition(fixture.transitionId()))),
                    ascii("state")))
            .containsExactly(ascii("FENCED_INDETERMINATE"));
      } finally {
        cancelled.set(true);
        release.countDown();
        old.cancel(true);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static StatefulRedisConnection<byte[], byte[]> delayedConnection(
      StatefulRedisConnection<byte[], byte[]> actual,
      String action,
      CountDownLatch entered,
      CountDownLatch release,
      java.util.concurrent.atomic.AtomicBoolean cancelled,
      java.util.concurrent.atomic.AtomicInteger calls,
      java.util.concurrent.CompletableFuture<Long> redisReply,
      java.util.concurrent.atomic.AtomicLong dispatchedAt) {
    var commands = actual.async();
    Object delayedCommands =
        java.lang.reflect.Proxy.newProxyInstance(
            io.lettuce.core.api.async.RedisAsyncCommands.class.getClassLoader(),
            new Class<?>[] {io.lettuce.core.api.async.RedisAsyncCommands.class},
            (proxy, method, args) -> {
              if (method.getName().equals("evalsha")
                  && args.length == 4
                  && args[3] instanceof byte[][] values
                  && values.length == 21
                  && action.equals(new String(values[17], StandardCharsets.US_ASCII))) {
                entered.countDown();
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                  throw new AssertionError("Delayed old invocation not released to Redis");
                if (cancelled.get()) throw new java.util.concurrent.CancellationException();
                Object[] original = args.clone();
                try {
                  dispatchedAt.set(CLOCK.millis());
                  var reply = (io.lettuce.core.RedisFuture<Long>) method.invoke(commands, original);
                  calls.incrementAndGet();
                  reply.whenComplete((value, failure) -> {
                    if (failure == null) redisReply.complete(value);
                    else redisReply.completeExceptionally(failure);
                  });
                  return reply;
                } catch (java.lang.reflect.InvocationTargetException failure) {
                  throw failure.getCause();
                }
              }
              try {
                return method.invoke(commands, args);
              } catch (java.lang.reflect.InvocationTargetException failure) {
                throw failure.getCause();
              }
            });
    return (StatefulRedisConnection<byte[], byte[]>)
        java.lang.reflect.Proxy.newProxyInstance(
            StatefulRedisConnection.class.getClassLoader(),
            new Class<?>[] {StatefulRedisConnection.class},
            (proxy, method, args) -> {
              if (method.getName().equals("async")) return delayedCommands;
              try {
                return method.invoke(actual, args);
              } catch (java.lang.reflect.InvocationTargetException failure) {
                throw failure.getCause();
              }
            });
  }
}
