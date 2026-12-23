package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Facts;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Generation;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.SettlementClaim;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicySource;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseSettlement;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseSubjectKeys;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl.ControlUiPrimaryIdentity;
import net.firedevops.firemud.accountservice.service.session.AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Flyway/PostgreSQL owner storage. Repository cases use controlled primary, authority and
 * signer inputs. The retained-key rotation and signing refusal cases use real envelope cryptography
 * with temporary test custody. Signing refusal also uses actual Account source, primary
 * authentication, mounted signing and JWT validation with controlled upstream inputs. Coordination
 * creates receipts through the owner adapter with controlled transport responses.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountControlUiIssuancePostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void replayLockPreservesTheCallerTimeoutAndRemainsHeldUntilCommit() throws Exception {
    Context c = context();
    try (var owner = c.dataSource.getConnection();
        var observer = c.dataSource.getConnection()) {
      var source = new SingleConnectionDataSource(owner, true);
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
      var ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
      var observerDsl = DSL.using(observer, SQLDialect.POSTGRES);
      var operations = new AccountControlUiIssuanceRepository(dsl);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
      transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      int ownerPid = ownerDsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      for (String lockTimeout : List.of("0", "100ms", "3s")) {
        transaction.executeWithoutResult(ignored -> {
          dsl.fetch("SELECT set_config('lock_timeout', ?, true)", lockTimeout);
          operations.lockReplayRequest(UUID.randomUUID());
          assertThat(dsl.fetchSingle("SHOW lock_timeout").get(0, String.class))
              .isEqualTo(lockTimeout);
          assertThat(advisoryLockCount(observerDsl, ownerPid)).isEqualTo(1L);
        });
        assertThat(ownerDsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class))
            .isEqualTo(ownerPid);
        assertThat(advisoryLockCount(observerDsl, ownerPid)).isZero();
      }
    }
  }

  @Test
  void replayLockTimesOutWhileExactRequestIsHeldAndCanAcquireAfterRelease() throws Exception {
    Context c = context();
    UUID requestId = UUID.randomUUID();
    try (var holder = c.dataSource.getConnection();
        var contender = c.dataSource.getConnection()) {
      var holderDsl = DSL.using(holder, SQLDialect.POSTGRES);
      var contenderSource = new SingleConnectionDataSource(contender, true);
      var contenderDsl =
          DSL.using(new TransactionAwareDataSourceProxy(contenderSource), SQLDialect.POSTGRES);
      var observerDsl = DSL.using(contender, SQLDialect.POSTGRES);
      var operations = new AccountControlUiIssuanceRepository(contenderDsl);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(contenderSource));
      transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      int holderPid = holderDsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      holder.setAutoCommit(false);
      try {
        holderDsl.fetch(
            "SELECT pg_advisory_xact_lock(hashtextextended(?::text, ?))",
            requestId,
            "control-ui-issuance-replay".hashCode());
        assertThat(advisoryLockCount(observerDsl, holderPid)).isOne();
        // The statement timeout is a distinct server-side backstop. A removed cap
        // or an overwritten stricter timeout would be 57014 rather than 55P03.
        for (String[] bounds :
            List.of(
                new String[] {"0", "5s"},
                new String[] {"100ms", "500ms"},
                new String[] {"3s", "2s"})) {
          assertThatThrownBy(() ->
                  transaction.executeWithoutResult(ignored -> {
                    contenderDsl.fetch("SELECT set_config('lock_timeout', ?, true)", bounds[0]);
                    contenderDsl.fetch(
                        "SELECT set_config('statement_timeout', ?, true)", bounds[1]);
                    operations.lockReplayRequest(requestId);
                  }))
              .isInstanceOfSatisfying(
                  DataAccessException.class,
                  failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
          assertThat(advisoryLockCount(observerDsl, holderPid)).isOne();
        }
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
      assertThat(advisoryLockCount(observerDsl, holderPid)).isZero();
      transaction.executeWithoutResult(ignored -> operations.lockReplayRequest(requestId));
    }
  }

  private static long advisoryLockCount(DSLContext observer, int ownerPid) {
    return observer
        .fetchSingle(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND pid = ? AND granted",
            ownerPid)
        .get(0, Long.class);
  }

  @Test
  void subjectCustodyRefusesUnpinnedGenerationAndBoundsInventory() {
    Context c = context();
    var repository = new AccountCredentialAdmissionReservationRepository(c.dsl);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(c.dataSource));
    var pinned = new Generation("controlled", "key-1", 60_000);
    var stale = new Generation("controlled", "key-2", 60_000);
    var changedWindow = new Generation("controlled", "key-1", 30_000);
    String candidate = "rsh-v2-key-1-" + "0".repeat(64);
    String staleCandidate = "rsh-v2-key-2-" + "0".repeat(64);
    UUID token = UUID.randomUUID();
    var facts = new Facts(0, 120_000, "{}");
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.tryClaim(pinned, candidate, token, 8_000, facts)))
        .isFalse();
    c.dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + "(singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        pinned.scope(),
        pinned.keyId(),
        pinned.windowMillis());
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.tryClaim(stale, staleCandidate, token, 8_000, facts)))
        .isFalse();
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.tryClaim(changedWindow, candidate, token, 8_000, facts)))
        .isFalse();
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.tryClaim(pinned, candidate, token, 8_000, facts)))
        .isTrue();
    tx.executeWithoutResult(unused -> {
      // The same persisted candidate and lease must fail only with a different generation.
      assertThat(repository.lockForVerification(changedWindow, candidate, token)).isFalse();
      assertThat(repository.lockForVerification(pinned, candidate, token)).isTrue();
    });
    c.dsl.execute(
        "INSERT INTO account_credential_admission_reservations"
            + " (slot,candidate_key,lease_token,state,lease_until,window_start_ms,bucket_expiry_ms,settlement_facts,generation_scope,generation_key_id,generation_window_millis)"
            + " SELECT slot,'rsh-v2-key-1-' || lpad(to_hex(slot),64,'0'),md5(slot::text)::uuid,"
            + " 'HELD',clock_timestamp()+interval '10 minutes',0,120000,'{}','controlled','key-1',60000"
            + " FROM generate_series(2,4096) AS slots(slot)");
    assertThat(
            tx.<Boolean>execute(unused ->
                repository.tryClaim(
                    pinned, "rsh-v2-key-1-" + "f".repeat(64), UUID.randomUUID(), 8_000, facts)))
        .isFalse();
  }

  @Test
  void subjectCustodyPreservesExpiredDebtAndFencesDistinctSettlers() {
    Context c = context();
    var repository = new AccountCredentialAdmissionReservationRepository(c.dsl);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(c.dataSource));
    var generation = new Generation("controlled", "key-1", 60_000);
    c.dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + "(singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    String candidate = "rsh-v2-key-1-" + "1".repeat(64);
    UUID held = UUID.randomUUID();
    UUID firstSettler = UUID.randomUUID();
    UUID secondSettler = UUID.randomUUID();
    var facts = new Facts(0, 120_000, "{}");
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.tryClaim(generation, candidate, held, 8_000, facts)))
        .isTrue();
    assertThat(
            tx.<SettlementClaim>execute(unused ->
                repository.claimSettlement(generation, candidate, held, firstSettler, 8_000)))
        .isEqualTo(new SettlementClaim(candidate, facts, true));
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.releaseKnownNonFailure(generation, candidate, held)))
        .isFalse();
    assertThat(
            tx.<SettlementClaim>execute(unused ->
                repository.claimSettlement(generation, candidate, null, secondSettler, 8_000)))
        .isNull();
    c.dsl.execute(
        "UPDATE account_credential_admission_reservations"
            + " SET lease_until=clock_timestamp()-interval '1 second' WHERE lease_token=?",
        firstSettler);
    assertThat(
            tx.<SettlementClaim>execute(unused ->
                repository.claimSettlement(generation, candidate, null, secondSettler, 8_000)))
        .isEqualTo(new SettlementClaim(candidate, facts, false));
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.releaseSettled(generation, candidate, firstSettler)))
        .isFalse();
    assertThat(
            tx.<Boolean>execute(unused ->
                repository.releaseWithVerifiedWindow(
                    generation, candidate, secondSettler, 120_000)))
        .isTrue();
  }

  @Test
  void expiredSubjectCustodyCannotTakeOverWhileVerificationTransactionHoldsTheRow()
      throws Exception {
    Context c = context();
    var repository = new AccountCredentialAdmissionReservationRepository(c.dsl);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(c.dataSource));
    var generation = new Generation("controlled", "key-1", 60_000);
    c.dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + "(singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    String candidate = "rsh-v2-key-1-" + "2".repeat(64);
    UUID held = UUID.randomUUID();
    UUID settler = UUID.randomUUID();
    var facts = new Facts(0, 120_000, "{}");
    var verifierReady = new CountDownLatch(1);
    var claimed = new CountDownLatch(1);
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var verifier =
          executor.submit(() -> {
            verifierReady.countDown();
            assertThat(claimed.await(5, TimeUnit.SECONDS)).isTrue();
            tx.executeWithoutResult(unused -> {
              assertThat(repository.lockForVerification(generation, candidate, held)).isTrue();
              locked.countDown();
              try {
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
              }
            });
            return null;
          });
      try {
        assertThat(verifierReady.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(
                tx.<Boolean>execute(
                    unused -> repository.tryClaim(generation, candidate, held, 5_000, facts)))
            .isTrue();
        claimed.countDown();
        assertThat(locked.await(3, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        boolean expired = false;
        do {
          expired =
              Boolean.TRUE.equals(
                  c.dsl
                      .fetchSingle(
                          "SELECT lease_until<=clock_timestamp()"
                              + " FROM account_credential_admission_reservations WHERE lease_token=?",
                          held)
                      .get(0, Boolean.class));
          if (!expired) Thread.sleep(15);
        } while (!expired && System.nanoTime() < deadline);
        assertThat(expired).isTrue();
        assertThatThrownBy(() ->
                tx.<SettlementClaim>execute(unused ->
                    repository.claimSettlement(generation, candidate, null, settler, 8_000)))
            .isInstanceOfSatisfying(
                DataAccessException.class, e -> assertThat(e.sqlState()).isEqualTo("55P03"));
      } finally {
        claimed.countDown();
        release.countDown();
      }
      verifier.get(3, TimeUnit.SECONDS);
    }
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.lockForVerification(generation, candidate, held)))
        .isFalse();
    assertThat(
            tx.<SettlementClaim>execute(
                unused -> repository.claimSettlement(generation, candidate, null, settler, 8_000)))
        .isEqualTo(new SettlementClaim(candidate, facts, true));
    assertThat(
            tx.<Boolean>execute(
                unused -> repository.lockForVerification(generation, candidate, held)))
        .isFalse();
  }

  @Test
  void controlledSubjectCustodyAccountsOrdinaryFailureAfterVerificationTransaction() {
    Context c = context();
    var repository = new AccountCredentialAdmissionReservationRepository(c.dsl);
    var transactions = new DataSourceTransactionManager(c.dataSource);
    var tx = new TransactionTemplate(transactions);
    var generation = new Generation("controlled", "key-1", 60_000);
    c.dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + "(singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    Instant now = Instant.parse("2026-12-11T10:00:10Z");
    var policy =
        new AccountCredentialAbusePolicy(
            generation.scope(),
            now.minusSeconds(60),
            now.plusSeconds(3600),
            Duration.ofSeconds(60),
            Duration.ofSeconds(120),
            2,
            16,
            1_000_000,
            4096,
            100,
            1000,
            Duration.ofSeconds(2),
            Duration.ofSeconds(5),
            Duration.ofSeconds(10),
            Duration.ofSeconds(1),
            List.of(new AccountCredentialAbusePolicy.Rule(3, 2, 10, Duration.ofSeconds(1))));
    var acknowledgements = new java.util.concurrent.atomic.AtomicInteger();
    AccountCredentialAbuseService.Backend backend =
        new AccountCredentialAbuseService.Backend() {
          @Override
          public AccountCredentialAbusePolicy.Signals admit(
              AccountCredentialAbusePolicy input,
              AccountCredentialAbuseService.Buckets keys,
              Instant at) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            Long held =
                c.dsl
                    .fetchSingle(
                        "SELECT count(*) FROM account_credential_admission_reservations WHERE state='HELD'")
                    .get(0, Long.class);
            assertThat(held).isEqualTo(1L);
            return new AccountCredentialAbusePolicy.Signals(0, 0, 0);
          }

          @Override
          public boolean recordFailure(
              AccountCredentialAbusePolicy input,
              AccountCredentialAbuseService.Buckets keys,
              Instant at) {
            throw new AssertionError("Controlled SQL custody must use its captured settlement");
          }

          @Override
          public boolean settleRetainedFailure(AccountCredentialAbuseSettlement facts, Instant at) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            Long settling =
                c.dsl
                    .fetchSingle(
                        "SELECT count(*) FROM account_credential_admission_reservations WHERE state='SETTLING'")
                    .get(0, Long.class);
            assertThat(settling).isEqualTo(1L);
            acknowledgements.incrementAndGet();
            return true;
          }
        };
    try (var key =
        new AccountCredentialAbuseSubjectKeys.DigestKey(generation.keyId(), new byte[32])) {
      var abuse =
          new AccountCredentialAbuseService(
              AccountCredentialAbusePolicySource.controlled(policy, key),
              backend,
              Clock.fixed(now, ZoneOffset.UTC));
      var coordinator =
          new AccountCredentialAdmissionCoordinator(
              abuse, repository, abuse::settleRetainedFailure, transactions);
      var source =
          new AccountCredentialAbuseService.CredentialSourceContext(
              "192.0.2.1", AccountCredentialAbuseService.Transport.HTTP);
      var successful = coordinator.admit(source, "controlled@example.test");
      tx.executeWithoutResult(status -> {
        coordinator.lockVerification(successful);
        coordinator.completeVerificationWithoutFailure(successful);
        // A rolled-back verification must not publish release of its exact held reservation.
        status.setRollbackOnly();
      });
      tx.executeWithoutResult(unused -> {
        coordinator.lockVerification(successful);
        coordinator.completeVerificationWithoutFailure(successful);
      });
      assertThat(acknowledgements).hasValue(0);
      var denial = coordinator.admit(source, "controlled@example.test");
      tx.executeWithoutResult(unused -> coordinator.lockVerification(denial));
      coordinator.recordFailure(denial);
      assertThat(acknowledgements).hasValue(1);
      assertThat(
              c.dsl
                  .fetchSingle("SELECT count(*) FROM account_credential_admission_reservations")
                  .get(0, Long.class))
          .isZero();
    }
  }

  @Test
  void expiredDebtRequiresLaterWindowAndCannotBeReadmittedAfterClockRollback() {
    Context c = context();
    var repository = new AccountCredentialAdmissionReservationRepository(c.dsl);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(c.dataSource));
    var generation = new Generation("controlled", "key-1", 60_000);
    c.dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + "(singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    String candidate = "rsh-v2-key-1-" + "3".repeat(64);
    UUID held = UUID.randomUUID();
    UUID settler = UUID.randomUUID();
    var facts = new Facts(0, 120_000, "{}");
    Boolean claimed =
        tx.<Boolean>execute(
            unused -> repository.tryClaim(generation, candidate, held, 8_000, facts));
    assertThat(claimed).isTrue();
    SettlementClaim retained =
        tx.<SettlementClaim>execute(
            unused -> repository.claimSettlement(generation, candidate, held, settler, 8_000));
    assertThat(retained).isEqualTo(new SettlementClaim(candidate, facts, true));
    Boolean overlapping =
        tx.<Boolean>execute(
            unused -> repository.releaseWithVerifiedWindow(generation, candidate, settler, 60_000));
    assertThat(overlapping).isFalse();
    Boolean later =
        tx.<Boolean>execute(unused ->
            repository.releaseWithVerifiedWindow(generation, candidate, settler, 120_000));
    assertThat(later).isTrue();
    Boolean clockRolledBack =
        tx.<Boolean>execute(
            unused -> repository.tryClaim(generation, candidate, UUID.randomUUID(), 8_000, facts));
    assertThat(clockRolledBack).isFalse();
    Boolean fresh =
        tx.<Boolean>execute(unused ->
            repository.tryClaim(
                generation,
                candidate,
                UUID.randomUUID(),
                8_000,
                new Facts(120_000, 240_000, "{}")));
    assertThat(fresh).isTrue();
  }

  @Test
  void originalPreparedCandidateCommittedAndLostResponseReadBackExactOwnerBytes() {
    Context c = context();
    Fixture f = new Fixture(c);
    var prepared = f.prepare();
    assertThat(prepared.status).isEqualTo("PREPARED");
    assertThat(prepared.expiresAt).isEqualTo(prepared.issuedAt.plusSeconds(300));
    assertThat(prepared.expiryMillis()).isEqualTo(prepared.expiresAt.toEpochMilli() + 300_000L);
    assertThat(prepared.recoveryExpiry).isEqualTo(prepared.issuedAt.plusSeconds(60));
    var candidate = f.candidate(prepared);
    assertThat(candidate.status).isEqualTo("CANDIDATE");
    Transport transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    var committed = c.tx(() -> c.operations.commit(candidate, pending));
    assertThat(committed.stored.status).isEqualTo("COMMITTED");

    // Discard the commit response and re-read through a fresh repository instance/transaction.
    var reread =
        c.tx(() -> new AccountControlUiIssuanceRepository(c.dsl).findRequest(prepared.requestId));
    var recovered = c.tx(() -> c.operations.requireCommitted(reread));
    assertOriginal(prepared, recovered.stored);
    assertThat(recovered.tokenHash()).isEqualTo(candidate.tokenHash);
    assertThat(recovered.pendingRegistry()).isEqualTo(candidate.pendingRegistry);
    assertThat(recovered.activeRegistry()).isEqualTo(candidate.activeRegistry);
    assertThat(reread.expiryMillis()).isEqualTo(prepared.expiryMillis());
    var envelope =
        Objects.requireNonNull(
            c.tx(() -> c.operations.envelope(reread)),
            "Original protected response envelope readback required");
    assertThat(envelope.encrypted()).isEqualTo(f.encryptedResponse);
    assertThat(envelope.binding()).isEqualTo(f.ownerBinding);
    assertThat(c.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations"))).isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isEqualTo(1);
  }

  @Test
  void serviceCommitsPreparedBeforeSigningAndRecoversTheSameOriginalAfterRefusal(
      @TempDir Path temporary) throws Exception {
    var f =
        new AccountControlUiOwnerSourcesFixture(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword(),
            temporary,
            false);
    var lifecycle = new AccountControlUiSignerFixture(f, temporary);
    lifecycle.commit();
    Path custody = temporary.resolve("custody");
    writeTestKeyring(custody.resolve("encryption"), "enc1", (byte) 11);
    writeTestKeyring(custody.resolve("request-mac"), "mac1", (byte) 29);
    Clock clock = Clock.fixed(Instant.now().truncatedTo(ChronoUnit.SECONDS), ZoneOffset.UTC);
    var crypto =
        new AccountControlUiResponseCryptography(new AccountControlUiKeyring(custody), clock);
    var operations = new AccountControlUiIssuanceRepository(f.dsl);
    var signer = spy(lifecycle.signer);
    var registry = controlledRegistry(f, operations);
    var publicSource =
        new AccountJwtJwksTrustedSource(
            lifecycle.client, lifecycle.trust, lifecycle.desired, lifecycle.publication, f.manager);
    var actors =
        new AccountControlUiActorService(
            operations, f.authority, signer, registry, publicSource, f.fences, f.manager, clock);
    Function<Clock, AccountControlUiIssuanceService> issuance =
        currentClock ->
            new AccountControlUiIssuanceService(
                f.primary,
                null,
                new AccountControlUiIssuanceRepository(f.dsl),
                f.authority,
                f.fences,
                signer,
                crypto,
                registry,
                actors,
                f.manager,
                currentClock,
                300_000L,
                AccountControlUiOwnerSourcesFixture.CALLER);
    var first = new AtomicReference<AccountControlUiIssuanceRepository.Stored>();
    var refusal = new IllegalStateException("Controlled first signing refusal");
    doAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              var prepared = Objects.requireNonNull(f.tx(() -> operations.findRequest(f.request)));
              var captured = call.getArgument(0, AccountControlUiSignerOwner.Capture.class);
              var spec = call.getArgument(1, AccountControlUiSigningSpec.class);
              assertThat(prepared.status).isEqualTo("PREPARED");
              assertThat(prepared.tokenHash).isNull();
              assertThat(prepared.pendingRegistry).isNull();
              assertThat(prepared.activeRegistry).isNull();
              assertThat(prepared.operationId).isEqualTo(spec.operationId());
              assertThat(prepared.requestId).isEqualTo(spec.requestId());
              assertThat(prepared.jti).isEqualTo(spec.jti());
              assertThat(prepared.claims)
                  .containsExactly(AccountControlUiAuthority.canonical(spec.claims()));
              assertThat(prepared.signerReceipt).containsExactly(captured.receipt());
              assertThat(prepared.issuedAt).isEqualTo(clock.instant());
              assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes")))
                  .isZero();
              if (first.compareAndSet(null, prepared)) {
                throw refusal;
              }
              assertOriginal(first.get(), prepared);
              return call.callRealMethod();
            })
        .when(signer)
        .sign(any(), any(), any());

    var request = f.request(AccountControlUiOwnerSourcesFixture.OTP);
    var environment = f.terms.captureCurrentEnvironmentBoundary();
    try (var peer =
        AccountControlUiOwnerSourcesFixture.withPeer(AccountControlUiOwnerSourcesFixture.CALLER)) {
      assertThatThrownBy(() -> issuance.apply(clock).issue(request, environment)).isSameAs(refusal);
      assertThat(f.challenges.findByAccountId(f.account.getId())).isEmpty();
      var retained = f.tx(() -> operations.findRequest(f.request));
      assertOriginal(first.get(), retained);
      assertThat(retained.status).isEqualTo("PREPARED");
      assertThat(retained.tokenHash).isNull();
      verifyNoInteractions(registry);

      var restarted = issuance.apply(Clock.offset(clock, Duration.ofSeconds(1)));
      try (var issued = restarted.issue(request, environment);
          var replayed = restarted.issue(request, environment)) {
        var committed = f.tx(() -> operations.findRequest(f.request));
        assertOriginal(retained, committed);
        assertThat(committed.status).isEqualTo("COMMITTED");
        assertThat(committed.tokenHash)
            .isEqualTo(AccountControlUiIssuanceRepository.hash(issued.compactBytes()));
        assertThat(replayed.compactBytes()).containsExactly(issued.compactBytes());
        assertThat(replayed.expiresAt()).isEqualTo(retained.expiresAt);
        assertThat(replayed.recoveryExpiresAt()).isEqualTo(retained.recoveryExpiry);
      }
    }
    verify(signer, times(2)).sign(any(), any(), any());
    verify(registry).registerPending(anyString(), any(byte[].class), anyLong());
    assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations"))).isEqualTo(1);
    assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isEqualTo(1);
  }

  private static AccountControlUiCoordination controlledRegistry(
      AccountControlUiOwnerSourcesFixture f, AccountControlUiIssuanceRepository operations) {
    var registry = mock(AccountControlUiCoordination.class);
    var activated = new AtomicReference<AccountControlUiIssuanceRepository.Committed>();
    when(registry.registerPending(anyString(), any(byte[].class), anyLong()))
        .thenAnswer(call -> {
          var candidate = f.tx(() -> operations.findRequest(f.request));
          return new Transport(candidate)
              .client.registerPending(
                  call.getArgument(0), call.getArgument(1), call.getArgument(2));
        });
    when(registry.activate(any()))
        .thenAnswer(call -> {
          var original = call.getArgument(0, AccountControlUiIssuanceRepository.Committed.class);
          var receipt =
              new Transport(original.stored, original.activeRegistry()).client.activate(original);
          activated.set(original);
          return receipt;
        });
    when(registry.readActive(anyString()))
        .thenAnswer(call -> {
          var original = activated.get();
          return original != null && original.tokenHash().equals(call.getArgument(0))
              ? original.activeRegistry()
              : null;
        });
    return registry;
  }

  private static void writeTestKeyring(Path directory, String id, byte fill) throws Exception {
    byte[] key = new byte[32];
    Arrays.fill(key, fill);
    Files.writeString(
        Files.createDirectories(directory).resolve("keyring"),
        "firemud-account-response-envelope-keyring-v1\nactive "
            + id
            + " "
            + Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            + "\n");
  }

  @Test
  void concurrentOwnerRequestSelectionRetainsOneOriginalPreparedCapture() throws Exception {
    Context c = context();
    Fixture f = new Fixture(c);
    UUID callerContext = UUID.randomUUID();
    Instant issuedAt = Instant.ofEpochSecond(Instant.now().getEpochSecond());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      java.util.concurrent.Callable<AccountControlUiIssuanceRepository.Stored> attempt =
          () -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS))
              throw new AssertionError("Owner selection start timed out");
            return c.tx(() -> {
              c.operations.lockReplayRequest(f.request);
              var existing = c.operations.findRequest(f.request);
              if (existing != null) return existing;
              return c.operations.prepare(
                  f.request,
                  "spiffe://test-only/control-ui",
                  callerContext,
                  "test-mac1",
                  "c".repeat(64),
                  f.primary,
                  f.authority,
                  f.signer,
                  issuedAt,
                  300_000L);
            });
          };
      var first = workers.submit(attempt);
      var second = workers.submit(attempt);
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      var firstResult = first.get(20, TimeUnit.SECONDS);
      var secondResult = second.get(20, TimeUnit.SECONDS);
      assertThat(firstResult.status).isEqualTo("PREPARED");
      assertOriginal(firstResult, secondResult);
      assertThat(secondResult.operationId).isEqualTo(firstResult.operationId);
      assertThat(secondResult.jti).isEqualTo(firstResult.jti);
      assertThat(secondResult.callerContextId).isEqualTo(callerContext);
      assertThat(secondResult.claims).containsExactly(firstResult.claims);
      assertThat(secondResult.sources).containsExactly(firstResult.sources);
      assertThat(secondResult.bundle).containsExactly(firstResult.bundle);
      assertThat(secondResult.signerReceipt).containsExactly(firstResult.signerReceipt);
      assertThat(c.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations")))
          .isEqualTo(1);
      assertThat(c.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isZero();
    } finally {
      start.countDown();
    }
  }

  @Test
  void retainedEncryptedOwnerResponseRecoversAfterRealKeyRotationAndRepositoryRestart(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path custody) throws Exception {
    Context c = context();
    Fixture f = new Fixture(c);
    var prepared = f.prepare();
    java.nio.file.Path encryption =
        java.nio.file.Files.createDirectories(custody.resolve("encryption"));
    byte[] oldKey = new byte[32];
    byte[] newKey = new byte[32];
    java.util.Arrays.fill(oldKey, (byte) 11);
    java.util.Arrays.fill(newKey, (byte) 23);
    String oldEncoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(oldKey);
    String newEncoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(newKey);
    String header = "firemud-account-response-envelope-keyring-v1\n";
    java.nio.file.Files.writeString(
        encryption.resolve("keyring"), header + "active enc-old " + oldEncoded + "\n");
    Clock clock = Clock.fixed(prepared.issuedAt, java.time.ZoneOffset.UTC);
    var crypto =
        new AccountControlUiResponseCryptography(new AccountControlUiKeyring(custody), clock);
    byte[] credential = bytes("test-only-control-ui-response-not-a-runtime-token");
    byte[] sealed = crypto.seal(credential, f.ownerBinding, prepared.recoveryExpiry);
    var candidate =
        c.tx(() ->
            c.operations.bindCandidate(prepared, "d".repeat(64), sealed, f.ownerBinding, f.signer));
    Transport transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    c.tx(() -> c.operations.commit(candidate, pending));
    var operationsBefore =
        c.dsl
            .fetch(
                "SELECT row_to_json(t)::text FROM account_control_ui_issuance_operations t ORDER BY 1")
            .getValues(0, String.class);
    var envelopesBefore =
        c.dsl
            .fetch(
                "SELECT row_to_json(t)::text FROM account_control_ui_response_envelopes t ORDER BY 1")
            .getValues(0, String.class);
    assertThat(operationsBefore).hasSize(1);
    assertThat(envelopesBefore).hasSize(1);
    java.nio.file.Files.writeString(
        encryption.resolve("keyring"),
        header
            + "active enc-new "
            + newEncoded
            + "\nretiring enc-old "
            + prepared.recoveryExpiry.plusSeconds(60).toEpochMilli()
            + " "
            + oldEncoded
            + "\n");
    var restarted = new AccountControlUiIssuanceRepository(c.dsl);
    var reread = c.tx(() -> restarted.findRequest(prepared.requestId));
    c.tx(() -> restarted.requireCommitted(reread));
    var envelope = Objects.requireNonNull(c.tx(() -> restarted.envelope(reread)));
    var rotatedCrypto =
        new AccountControlUiResponseCryptography(new AccountControlUiKeyring(custody), clock);
    assertThat(envelope.encrypted()).containsExactly(sealed);
    assertThat(envelope.binding()).containsExactly(f.ownerBinding);
    assertThat(rotatedCrypto.open(envelope.encrypted(), envelope.binding(), reread.recoveryExpiry))
        .containsExactly(credential);
    assertThatThrownBy(() ->
            rotatedCrypto.open(
                envelope.encrypted(), bytes("different-owner"), reread.recoveryExpiry))
        .isInstanceOf(AccountResponseEnvelopeCryptography.IntegrityException.class);
    java.nio.file.Files.writeString(
        encryption.resolve("keyring"), header + "active enc-new " + newEncoded + "\n");
    assertThatThrownBy(() ->
            rotatedCrypto.open(envelope.encrypted(), envelope.binding(), reread.recoveryExpiry))
        .isInstanceOf(AccountResponseEnvelopeKeyring.KeyUnavailableException.class);
    assertThat(
            c.dsl
                .fetch(
                    "SELECT row_to_json(t)::text FROM account_control_ui_issuance_operations t ORDER BY 1")
                .getValues(0, String.class))
        .isEqualTo(operationsBefore);
    assertThat(
            c.dsl
                .fetch(
                    "SELECT row_to_json(t)::text FROM account_control_ui_response_envelopes t ORDER BY 1")
                .getValues(0, String.class))
        .isEqualTo(envelopesBefore);
  }

  @Test
  void lateCommitRollbackPreservesExactCandidateAndOriginalEnvelope() {
    Context c = context();
    Fixture f = new Fixture(c);
    var prepared = f.prepare();
    var candidate = f.candidate(prepared);
    var rowsBefore =
        c.dsl.fetch(
            "SELECT to_jsonb(o)::text AS wire FROM account_control_ui_issuance_operations o");
    var envelopesBefore =
        c.dsl.fetch(
            "SELECT to_jsonb(e)::text AS wire FROM account_control_ui_response_envelopes e");
    assertThat(rowsBefore).hasSize(1);
    assertThat(envelopesBefore).hasSize(1);
    Transport transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    assertThatThrownBy(() ->
            c.tx(() -> {
              var committed = c.operations.commit(candidate, pending);
              assertThat(committed.stored.status).isEqualTo("COMMITTED");
              assertThat(c.operations.findRequest(candidate.requestId).status)
                  .isEqualTo("COMMITTED");
              throw new IllegalStateException("deliberate rollback after issuance commit");
            }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("deliberate rollback after issuance commit");
    assertThat(
            c.dsl.fetch(
                "SELECT to_jsonb(o)::text AS wire FROM account_control_ui_issuance_operations o"))
        .isEqualTo(rowsBefore);
    assertThat(
            c.dsl.fetch(
                "SELECT to_jsonb(e)::text AS wire FROM account_control_ui_response_envelopes e"))
        .isEqualTo(envelopesBefore);
    var retained = c.tx(() -> c.operations.findRequest(candidate.requestId));
    assertThat(retained.status).isEqualTo("CANDIDATE");
    assertOriginal(candidate, retained);
    assertThatThrownBy(() -> c.tx(() -> c.operations.requireCommitted(retained)))
        .isInstanceOf(IllegalStateException.class);
    var recovered = c.tx(() -> c.operations.commit(retained, pending));
    assertThat(recovered.stored.status).isEqualTo("COMMITTED");
    assertOriginal(candidate, recovered.stored);
    var envelope = Objects.requireNonNull(c.tx(() -> c.operations.envelope(recovered.stored)));
    assertThat(envelope.encrypted()).containsExactly(f.encryptedResponse);
    assertThat(envelope.binding()).containsExactly(f.ownerBinding);
  }

  @Test
  void replayDenialsPersistBoundedHistoryWithoutChangingRetainedIssuanceAccountOrOtp() {
    Context c = context();
    Fixture f = new Fixture(c);
    var original = f.prepare(300_000L, AccountControlUiOwnerSourcesFixture.CALLER);
    var issuanceBefore = issuanceRow(c, original.requestId);
    c.tx(() ->
        c.dsl.execute(
            "INSERT INTO account_email_login_challenge"
                + " (account_id, code_hash, expires_at, resend_available_at, created_at, updated_at)"
                + " SELECT id, 'test-only-original-otp-hash', CURRENT_TIMESTAMP + INTERVAL '5 minutes',"
                + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP FROM accounts WHERE account_uuid = ?",
            f.actor));
    var accountBefore =
        Objects.requireNonNull(
                c.dsl.fetchOne("SELECT * FROM accounts WHERE account_uuid = ?", f.actor))
            .intoMap();
    var otpBefore =
        Objects.requireNonNull(c.dsl.fetchOne("SELECT * FROM account_email_login_challenge"))
            .intoMap();
    var primary = mock(AccountServiceImpl.class);
    var cryptography = mock(AccountControlUiResponseCryptography.class);
    when(cryptography.requestDigest(anyString(), any(byte[].class))).thenReturn("a".repeat(64));
    var service = replayService(c, c.operations, primary, cryptography);
    var request =
        new AccountControlUiIssuanceService.Request(
            original.requestId,
            "owner@example.test",
            "wrong-secret",
            original.tenantId,
            original.callerContextId);
    try (var peer = AccountControlUiOwnerSourcesFixture.withPeer(original.caller)) {
      for (int failure = 1; failure <= 5; failure++) {
        assertThatThrownBy(() -> service.issue(request, mock(CapturedEnvironmentBoundary.class)))
            .isInstanceOf(AccountControlUiIssuanceService.IdempotencyConflictException.class);
        // A fresh transaction/repository observes the denial's committed history.
        assertThat(
                c.<Integer>tx(() ->
                    new AccountControlUiIssuanceRepository(c.dsl).countReplayFailures(original)))
            .isEqualTo(failure);
      }
      // Even a now-correct secret cannot reach its MAC verifier after budget exhaustion.
      when(cryptography.requestDigest(anyString(), any(byte[].class)))
          .thenReturn(original.requestDigest);
      assertThatThrownBy(() -> service.issue(request, mock(CapturedEnvironmentBoundary.class)))
          .isInstanceOf(AccountControlUiIssuanceService.IdempotencyConflictException.class);
    }
    verify(cryptography, times(5)).requestDigest(anyString(), any(byte[].class));
    verifyNoInteractions(primary);
    assertThat(
            Objects.requireNonNull(
                    c.dsl.fetchOne("SELECT * FROM accounts WHERE account_uuid = ?", f.actor))
                .intoMap())
        .isEqualTo(accountBefore);
    assertThat(
            Objects.requireNonNull(c.dsl.fetchOne("SELECT * FROM account_email_login_challenge"))
                .intoMap())
        .isEqualTo(otpBefore);
    assertThat(issuanceRow(c, original.requestId))
        .usingRecursiveComparison()
        .isEqualTo(issuanceBefore);
    var independent =
        c.tx(() ->
            c.operations.prepare(
                UUID.randomUUID(),
                original.caller,
                UUID.randomUUID(),
                "test-mac1",
                "c".repeat(64),
                f.primary,
                f.authority,
                f.signer,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                300_000L));
    assertThat(c.<Integer>tx(() -> c.operations.countReplayFailures(independent))).isZero();

    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "INSERT INTO account_control_ui_issuance_replay_failures VALUES (?, ?, 1)",
                    independent.operationId,
                    original.requestId)))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("exact original request");
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "INSERT INTO account_control_ui_issuance_replay_failures VALUES (?, ?, 6)",
                    original.operationId,
                    original.requestId)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_control_ui_issuance_replay_failures SET failure_number = 1")))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("immutable");
    assertThatThrownBy(() ->
            c.tx(() -> c.dsl.execute("DELETE FROM account_control_ui_issuance_replay_failures")))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("immutable");
    assertThatThrownBy(
            () -> c.tx(() -> c.dsl.execute("TRUNCATE account_control_ui_issuance_replay_failures")))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("immutable");
  }

  @Test
  void maintenanceStatementTimeoutPreservesStricterConfiguration() {
    Context c = context();
    for (int configured : new int[] {0, 100, 750, 1200}) {
      c.tx(() -> {
        c.dsl.fetch("SELECT set_config('statement_timeout', ?, true)", configured + "ms");
        c.operations.boundRevocationMaintenanceQueries();
        assertThat(
                c.dsl
                    .fetchSingle(
                        "SELECT setting::integer FROM pg_catalog.pg_settings"
                            + " WHERE name = 'statement_timeout'")
                    .get(0, Integer.class))
            .isEqualTo(configured == 0 ? 750 : Math.min(configured, 750));
        return null;
      });
    }
  }

  @Test
  void concurrentReplayGuessesShareOneFiveFailureBudget() throws Exception {
    Context c = context();
    var connectionOptions = new java.util.Properties();
    connectionOptions.setProperty("options", "-c lock_timeout=10s -c statement_timeout=12s");
    c.dataSource.setConnectionProperties(connectionOptions);
    Fixture f = new Fixture(c);
    var original = f.prepare(300_000L, AccountControlUiOwnerSourcesFixture.CALLER);
    var issuanceBefore = issuanceRow(c, original.requestId);
    var primary = mock(AccountServiceImpl.class);
    var cryptography = mock(AccountControlUiResponseCryptography.class);
    when(cryptography.requestDigest(anyString(), any(byte[].class))).thenReturn("a".repeat(64));
    var firstLockHeld = new CountDownLatch(1);
    var releaseFirstLock = new CountDownLatch(1);
    var holderPid = new AtomicReference<Integer>();
    var replayOperations =
        new AccountControlUiIssuanceRepository(c.dsl) {
          @Override
          void lockReplayRequest(UUID requestId) {
            try {
              super.lockReplayRequest(requestId);
              int pid = c.dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
              if (holderPid.compareAndSet(null, pid)) {
                firstLockHeld.countDown();
                try {
                  if (!releaseFirstLock.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("First replay lock was not released");
                  }
                } catch (InterruptedException failure) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError("Interrupted first replay lock holder", failure);
                }
              }
            } catch (DataAccessException failure) {
              // Only this pre-credential acquisition is safe to retry after transaction rollback.
              if ("55P03".equals(failure.sqlState())) {
                throw new ReplayLockAcquisitionTimedOut(failure);
              }
              throw failure;
            }
          }
        };
    var service = replayService(c, replayOperations, primary, cryptography);
    var request =
        new AccountControlUiIssuanceService.Request(
            original.requestId,
            "owner@example.test",
            "wrong-secret",
            original.tenantId,
            original.callerContextId);
    var start = new CountDownLatch(1);
    var workers = Executors.newFixedThreadPool(8);
    var attempts = new java.util.ArrayList<java.util.concurrent.Future<?>>();
    try {
      for (int index = 0; index < 8; index++) {
        attempts.add(
            workers.submit(() -> {
              try (var peer = AccountControlUiOwnerSourcesFixture.withPeer(original.caller)) {
                if (!start.await(10, TimeUnit.SECONDS))
                  throw new AssertionError("Replay start timed out");
                requireReplayCredentialConflict(service, request);
              }
              return null;
            }));
      }
      start.countDown();
      assertThat(firstLockHeld.await(5, TimeUnit.SECONDS)).isTrue();
      long contentionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      boolean observedWaiter = false;
      while (System.nanoTime() - contentionDeadline < 0) {
        observedWaiter =
            c.dsl
                .fetchSingle(
                    """
                    SELECT EXISTS (
                      SELECT 1 FROM pg_locks held JOIN pg_locks waiting
                      USING (locktype, database, classid, objid, objsubid)
                      WHERE held.locktype = 'advisory' AND held.pid = ?
                        AND held.granted AND NOT waiting.granted AND waiting.pid <> held.pid
                    )
                    """,
                    holderPid.get())
                .get(0, Boolean.class);
        if (observedWaiter) break;
        Thread.sleep(10);
      }
      assertThat(observedWaiter).as("another replay backend waits on the held request").isTrue();
      releaseFirstLock.countDown();
      for (var attempt : attempts) attempt.get(15, TimeUnit.SECONDS);
    } finally {
      releaseFirstLock.countDown();
      attempts.forEach(attempt -> attempt.cancel(true));
      workers.shutdownNow();
      assertThat(workers.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(c.<Integer>tx(() -> c.operations.countReplayFailures(original))).isEqualTo(5);
    verify(cryptography, times(5)).requestDigest(anyString(), any(byte[].class));
    verifyNoInteractions(primary);
    assertThat(issuanceRow(c, original.requestId))
        .usingRecursiveComparison()
        .isEqualTo(issuanceBefore);
  }

  private static void requireReplayCredentialConflict(
      AccountControlUiIssuanceService service, AccountControlUiIssuanceService.Request request) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      try {
        service.issue(request, mock(CapturedEnvironmentBoundary.class));
        throw new AssertionError("Expected the replay request to end in a credential conflict");
      } catch (AccountControlUiIssuanceService.IdempotencyConflictException expected) {
        return;
      } catch (ReplayLockAcquisitionTimedOut contention) {
        // TransactionTemplate has already rolled back. A rollback failure cannot reach this catch.
        if (System.nanoTime() - deadline >= 0) {
          throw new AssertionError("Replay lock acquisition retry budget expired", contention);
        }
      }
    }
  }

  private static final class ReplayLockAcquisitionTimedOut extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private ReplayLockAcquisitionTimedOut(DataAccessException failure) {
      super(failure);
    }
  }

  private static java.util.Map<String, Object> issuanceRow(Context c, UUID requestId) {
    return Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_control_ui_issuance_operations WHERE request_id = ?",
                requestId))
        .intoMap();
  }

  private static AccountControlUiIssuanceService replayService(
      Context c,
      AccountControlUiIssuanceRepository operations,
      AccountServiceImpl primary,
      AccountControlUiResponseCryptography cryptography) {
    return new AccountControlUiIssuanceService(
        primary,
        null, // No implicit shared abuse policy or admitting fallback.
        operations,
        mock(AccountControlUiAuthority.class),
        mock(DraftAuthorizationFenceRepository.class),
        mock(AccountControlUiSignerOwner.class),
        cryptography,
        mock(AccountControlUiCoordination.class),
        mock(AccountControlUiActorService.class),
        Objects.requireNonNull(c.transaction.getTransactionManager()),
        Clock.systemUTC(),
        300_000L,
        AccountControlUiOwnerSourcesFixture.CALLER);
  }

  @Test
  void explicitlyConfiguredZeroMarginIsPresentOnNewOwnerRows() {
    Context c = context();
    var prepared = new Fixture(c).prepare(0L);

    assertThat(prepared.registryCleanupDeadlineEpochMillis)
        .isEqualTo(prepared.expiresAt.toEpochMilli());
  }

  @Test
  void changedOriginalAndDirectSqlByteOrTimingChangesCannotRewriteRetainedOperation() {
    Context c = context();
    Fixture f = new Fixture(c);
    var prepared = f.prepare();
    var candidate = f.candidate(prepared);
    Transport transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    c.tx(() -> c.operations.commit(candidate, pending));
    var changedRow =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_control_ui_issuance_operations WHERE request_id = ?",
                prepared.requestId),
            "Original issuance row required before changed-input definition");
    changedRow.set(
        changedRow.field("claims_payload", byte[].class), bytes("test-only-changed-original"));
    var changed = new AccountControlUiIssuanceRepository.Stored(changedRow);
    assertThatThrownBy(() -> c.tx(() -> c.operations.requireCommitted(changed)))
        .isInstanceOf(IllegalStateException.class);
    for (String column :
        List.of("claims_payload", "source_payload", "bundle_payload", "signer_receipt")) {
      assertThatThrownBy(() ->
              c.tx(() ->
                  c.dsl.execute(
                      "UPDATE account_control_ui_issuance_operations SET "
                          + column
                          + " = ? WHERE request_id = ?",
                      bytes("test-only-rewrite"),
                      prepared.requestId)))
          .isInstanceOf(DataAccessException.class);
    }
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_control_ui_issuance_operations"
                        + " SET recovery_expires_at = recovery_expires_at + INTERVAL '1 second' WHERE request_id = ?",
                    prepared.requestId)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_control_ui_response_envelopes"
                        + " SET encrypted_response = ? WHERE operation_id = ?",
                    bytes("test-only-envelope-rewrite"),
                    prepared.operationId)))
        .isInstanceOf(DataAccessException.class);
    // A new row cannot evade the actual PostgreSQL-specific recovery bound either.
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "INSERT INTO account_control_ui_issuance_operations"
                        + " (request_id, operation_id, token_jti, account_uuid, tenant_uuid, caller_workload, caller_context_id,"
                        + " request_mac_key_id, request_digest, claims_payload, source_payload, bundle_payload, signer_receipt,"
                        + " issued_at_epoch_second, expires_at_epoch_second, registry_cleanup_deadline_epoch_millis, recovery_expires_at, status)"
                        + " SELECT ?, ?, ?, account_uuid, tenant_uuid, caller_workload, caller_context_id, request_mac_key_id,"
                        + " request_digest, claims_payload, source_payload, bundle_payload, signer_receipt, issued_at_epoch_second,"
                        + " expires_at_epoch_second, registry_cleanup_deadline_epoch_millis, to_timestamp(issued_at_epoch_second + 61), 'PREPARED'"
                        + " FROM account_control_ui_issuance_operations WHERE request_id = ?",
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    prepared.requestId)))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("account_control_ui_recovery_expiry_bound");
    assertOriginal(prepared, c.tx(() -> c.operations.findRequest(prepared.requestId)));
  }

  @Test
  void
      durableRevokingDeniesCommittedRecoveryAndUnavailableExternalRevocationIsNotTerminalSuccess() {
    Context c = context();
    Fixture f = new Fixture(c);
    var prepared = f.prepare();
    var candidate = f.candidate(prepared);
    Transport transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    var committed = c.tx(() -> c.operations.commit(candidate, pending));
    var revoking = c.tx(() -> c.operations.beginRecoveryFailure(committed.stored));
    assertThat(revoking.status).isEqualTo("REVOKING");
    assertThatThrownBy(() -> c.tx(() -> c.operations.requireCommitted(committed.stored)))
        .isInstanceOf(IllegalStateException.class);
    when(transport.commands.get(any(byte[].class)))
        .thenThrow(new IllegalStateException("test-only transport unavailable"));
    assertThatThrownBy(() -> transport.client.revoke(revoking))
        .isInstanceOf(IllegalStateException.class);
    var held = c.tx(() -> c.operations.findRequest(prepared.requestId));
    assertThat(held.status).isEqualTo("REVOKING");
    assertOriginal(prepared, held);
    var revocation =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT revocation_receipt FROM account_control_ui_issuance_operations WHERE"
                    + " request_id = ?",
                prepared.requestId),
            "Durable non-authorizing issuance row must remain present");
    assertThat(revocation.get("revocation_receipt")).isNull();
    assertThat(c.tx(() -> c.operations.beginRecoveryFailure(held)).status).isEqualTo("REVOKING");

    byte[] revoked = AccountControlUiIssuanceRepository.revokedRegistry(held);
    doReturn(held.pendingRegistry, revoked).when(transport.commands).get(any(byte[].class));
    var receipt = transport.client.revoke(held);
    c.tx(() -> {
      c.operations.finishRecoveryFailure(held, receipt);
      return null;
    });
    assertThat(c.tx(() -> c.operations.findRequest(prepared.requestId)).status)
        .isEqualTo("REVOKED");
    assertThatThrownBy(() -> c.tx(() -> c.operations.requireCommitted(committed.stored)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void maintenanceOnlySelectsRevocationStrictlyBeforeItsCleanupDeadline() {
    Context c = context();
    var f = new Fixture(c);
    var candidate = f.candidate(f.prepare());
    var transport = new Transport(candidate);
    var pending =
        transport.client.registerPending(
            candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    var committed = c.tx(() -> c.operations.commit(candidate, pending));
    var revoking = c.tx(() -> c.operations.beginRecoveryFailure(committed.stored));
    long cutoff = revoking.registryCleanupDeadlineEpochMillis;
    assertThat(c.tx(() -> c.operations.nextDurableRevocation(null, cutoff - 1)).operationId)
        .isEqualTo(revoking.operationId);
    assertThat(c.tx(() -> c.operations.nextDurableRevocation(null, cutoff))).isNull();

    var registry = mock(AccountControlUiCoordination.class);
    when(registry.revoke(any()))
        .thenThrow(new IllegalStateException("test-only unavailable Coordination"));
    var clock = mock(Clock.class);
    when(clock.millis()).thenReturn(cutoff, cutoff - 1);
    var service =
        new AccountControlUiIssuanceService(
            mock(AccountServiceImpl.class),
            null,
            c.operations,
            mock(AccountControlUiAuthority.class),
            mock(DraftAuthorizationFenceRepository.class),
            mock(AccountControlUiSignerOwner.class),
            mock(AccountControlUiResponseCryptography.class),
            registry,
            mock(AccountControlUiActorService.class),
            Objects.requireNonNull(c.transaction.getTransactionManager()),
            clock,
            300_000L,
            AccountControlUiOwnerSourcesFixture.CALLER);
    service.retryDurableRevocation();
    verifyNoInteractions(registry);
    service.retryDurableRevocation();
    verify(registry).revoke(any());
    assertThat(c.tx(() -> c.operations.findRequest(revoking.requestId)).status)
        .isEqualTo("REVOKING");
    assertThatThrownBy(() -> c.tx(() -> c.operations.requireCommitted(committed.stored)))
        .isInstanceOf(IllegalStateException.class);
  }

  private static void assertOriginal(
      AccountControlUiIssuanceRepository.Stored original,
      AccountControlUiIssuanceRepository.Stored observed) {
    assertThat(observed.operationId).isEqualTo(original.operationId);
    assertThat(observed.requestId).isEqualTo(original.requestId);
    assertThat(observed.jti).isEqualTo(original.jti);
    assertThat(observed.accountId).isEqualTo(original.accountId);
    assertThat(observed.tenantId).isEqualTo(original.tenantId);
    assertThat(observed.scopeKind).isEqualTo(original.scopeKind);
    assertThat(observed.claims).isEqualTo(original.claims);
    assertThat(observed.sources).isEqualTo(original.sources);
    assertThat(observed.bundle).isEqualTo(original.bundle);
    assertThat(observed.signerReceipt).isEqualTo(original.signerReceipt);
    assertThat(observed.issuedAt).isEqualTo(original.issuedAt);
    assertThat(observed.expiresAt).isEqualTo(original.expiresAt);
    assertThat(observed.recoveryExpiry).isEqualTo(original.recoveryExpiry);
  }

  private static final class Fixture {
    final Context c;
    final UUID actor, tenant = UUID.randomUUID(), request = UUID.randomUUID();
    final ControlUiPrimaryIdentity primary = mock(ControlUiPrimaryIdentity.class);
    final AccountControlUiAuthority.Snapshot authority =
        mock(AccountControlUiAuthority.Snapshot.class);
    final AccountControlUiSignerOwner.Capture signer =
        mock(AccountControlUiSignerOwner.Capture.class);
    final byte[] encryptedResponse = bytes("test-only-opaque-encrypted-response-double");
    final byte[] ownerBinding = bytes("test-only-exact-envelope-owner-binding");

    Fixture(Context c) {
      this.c = c;
      actor =
          c.tx(() -> {
            Account account = new Account();
            String suffix = UUID.randomUUID().toString();
            account.setUsername("control-ui-" + suffix);
            account.setEmail(suffix + "@example.test");
            account.setPasswordHash("test-only-primary-hash");
            return new AccountRepository(c.dsl).save(account).getAccountUuid();
          });
      // Stipulated external creation evidence only; real source/claim triggers still execute.
      c.tx(() ->
          c.dsl.execute(
              "INSERT INTO account_fresh_tenant_identity_associations"
                  + " (schema_version, target_namespace, creation_request_id, operation_id, request_digest,"
                  + " canonical_tenant_id, source_game_row_id, source_game_tenant_key, provenance_kind, evidence_digest)"
                  + " VALUES (1, 'test-control', ?, ?, ?, ?, 1, ?, 'NEW_GAME_ROW', ?)",
              UUID.randomUUID(),
              UUID.randomUUID(),
              "sha256:" + "a".repeat(64),
              tenant,
              tenant.toString(),
              "sha256:" + "b".repeat(64)));
      when(primary.accountId()).thenReturn(actor);
      when(authority.actor()).thenReturn(actor);
      when(authority.tenant()).thenReturn(tenant);
      when(authority.scopeKind()).thenReturn(AccountControlUiAuthority.ScopeKind.TENANT);
      when(authority.optionalTenantId()).thenReturn(Optional.of(tenant));
      when(authority.scopedRoles()).thenReturn(Map.of(tenant.toString(), List.of("tenantAdmin")));
      when(authority.authorityTuple())
          .thenReturn(
              Map.of(
                  "issuerAuthGeneration",
                  1L,
                  "accountAuthorityGeneration",
                  1L,
                  "tenantAuthorityGeneration",
                  Map.of(tenant.toString(), 1L),
                  "membershipAuthorityGeneration",
                  Map.of(tenant.toString(), 1L),
                  "privateRealmGrantVersions",
                  List.of()));
      when(authority.membershipVersion()).thenReturn(Map.of(tenant.toString(), 1L));
      when(authority.issuanceFence()).thenReturn(1L);
      when(authority.evidence()).thenReturn(bytes("test-only-source-evidence-double"));
      when(authority.sources())
          .thenReturn(
              List.of(
                  new SourceEvidence(
                      SourceKind.ACCOUNT,
                      actor.toString(),
                      "1",
                      "1",
                      null,
                      null,
                      bytes("test-only-account-source"))));
      when(authority.accountIdentitySource()).thenReturn(Map.of("testOnly", true));
      when(authority.outboxCheckpoints()).thenReturn(List.of());
      when(signer.receipt()).thenReturn(bytes("test-only-signer-receipt-double"));
      when(signer.kid()).thenReturn("test-control-kid");
      when(signer.generation()).thenReturn("1");
    }

    AccountControlUiIssuanceRepository.Stored prepare() {
      return prepare(300_000L);
    }

    AccountControlUiIssuanceRepository.Stored prepare(long sessionSafetyMarginMillis) {
      return prepare(sessionSafetyMarginMillis, "spiffe://test-only/control-ui");
    }

    AccountControlUiIssuanceRepository.Stored prepare(
        long sessionSafetyMarginMillis, String caller) {
      return c.tx(() ->
          c.operations.prepare(
              request,
              caller,
              UUID.randomUUID(),
              "test-mac1",
              "c".repeat(64),
              primary,
              authority,
              signer,
              Instant.ofEpochSecond(Instant.now().getEpochSecond()),
              sessionSafetyMarginMillis));
    }

    AccountControlUiIssuanceRepository.Stored candidate(
        AccountControlUiIssuanceRepository.Stored original) {
      return c.tx(() ->
          c.operations.bindCandidate(
              original, "d".repeat(64), encryptedResponse, ownerBinding, signer));
    }
  }

  /** No Redis process or TLS proof: only actual owner adapter/receipt construction with doubles. */
  private static final class Transport {
    @SuppressWarnings("unchecked")
    final RedisCommands<byte[], byte[]> commands = mock(RedisCommands.class);

    @SuppressWarnings("unchecked")
    final StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);

    final AccountControlUiCoordination client;

    Transport(AccountControlUiIssuanceRepository.Stored original) {
      this(original, original.pendingRegistry);
    }

    Transport(AccountControlUiIssuanceRepository.Stored original, byte[] exactReadback) {
      var descriptor = AccountControlUiRegistryContract.descriptor();
      var catalog = mock(RedisScriptCatalog.class);
      when(catalog.require(AccountControlUiRegistryContract.SCRIPT_ID)).thenReturn(descriptor);
      when(connection.isOpen()).thenReturn(true);
      when(connection.getOptions())
          .thenReturn(ClientOptions.builder().autoReconnect(false).build());
      when(connection.sync()).thenReturn(commands);
      when(commands.aclWhoami()).thenReturn("account_coord_app");
      when(commands.scriptLoad(any(byte[].class)))
          .thenAnswer(invocation ->
              AccountControlUiCoordination.digest("SHA-1", invocation.getArgument(0)));
      doReturn(1L)
          .when(commands)
          .evalsha(
              anyString(), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
      doReturn(List.of(1L, 1L)).when(commands).dispatch(any(), any(), any());
      when(commands.pexpiretime(any(byte[].class))).thenReturn(original.expiryMillis());
      when(commands.get(any(byte[].class))).thenReturn(exactReadback);
      client =
          new AccountControlUiCoordination(
              () -> connection, new AcknowledgementRequirements(1, 1, 1000), catalog);
    }
  }

  private static Context context() {
    String schema = "control_ui_storage_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    var migration =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .placeholders(Map.of("serviceSchema", schema))
            .locations("classpath:db/migration");
    migration.load().migrate();
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return new Context(
        dsl, new AccountControlUiIssuanceRepository(dsl), transaction, source, schema);
  }

  private record Context(
      DSLContext dsl,
      AccountControlUiIssuanceRepository operations,
      TransactionTemplate transaction,
      DriverManagerDataSource dataSource,
      String schema) {
    <T> T tx(Supplier<T> action) {
      return transaction.execute(ignored -> action.get());
    }
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
