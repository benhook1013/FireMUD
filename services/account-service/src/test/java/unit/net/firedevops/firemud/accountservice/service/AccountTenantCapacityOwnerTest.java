package unit.net.firedevops.firemud.accountservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Deadline;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateExpiredException;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner;
import net.firedevops.firemud.common.account.authority.MembershipAuthorityEventV1Codec.AuthorityTuple;
import net.firedevops.firemud.common.account.authority.MembershipAuthorityEventV1Codec.TenantBillingCutoff;
import net.firedevops.firemud.common.account.authority.RuntimeMembershipAuthorityEvidenceValidator.Snapshot;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import org.jooq.ConnectionRunnable;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * Controlled ordering/denial only. Physical transaction and positive current-source proof are
 * separate.
 */
class AccountTenantCapacityOwnerTest {
  @AfterEach
  void clear() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
    TransactionSynchronizationManager.setActualTransactionActive(false);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
  }

  @Test
  void sharedRejectedUsageVectorsReachAccountReservationGuardWithoutWrites() throws Exception {
    var resource = getClass().getResourceAsStream("/capacity/capacity-admission-v1-vectors.json");
    assertThat(resource).isNotNull();
    try (resource) {
      var corpus = JsonMapper.builder().build().readTree(resource);
      assertThat(corpus.path("rejectedUsage").isArray()).isTrue();
      assertThat(corpus.path("rejectedUsage").size()).isPositive();
      for (var vector : corpus.path("rejectedUsage")) {
        DSLContext dsl = mock(DSLContext.class);
        Record usage = mock(Record.class);
        when(usage.get("held_units", Long.class))
            .thenReturn(TenantCapacityAdmission.decimal(vector.path("held").asText()));
        when(usage.get("used_units", Long.class))
            .thenReturn(TenantCapacityAdmission.decimal(vector.path("usage").asText()));
        when(dsl.fetchOne(anyString(), any(Object[].class))).thenReturn(usage);
        var request =
            CapacityAdmissionTestFixture.worldRequest(
                TenantCapacityAdmission.decimal(vector.path("capacityDelta").asText()));
        request.requireCommittable();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
          var repository = new AccountTenantCapacityRepository(dsl);
          assertThat(
                  repository.createWithLockedUsageIfQuotaAvailable(
                      request, repository.usage(request), request.evidence().expiresAt()))
              .as(vector.path("name").asText())
              .isEmpty();
          verify(dsl, never()).execute(anyString(), any(Object[].class));
        } finally {
          TransactionSynchronizationManager.setActualTransactionActive(false);
        }
      }
    }
  }

  @Test
  void exactReplayPrecedesFreshnessCurrentSourcesAndUsageEvenAfterOriginalExpiry()
      throws Exception {
    var f = new Fixture(true);
    f.databaseExpired = true;
    var result = f.owner.commit(f.request, f.request.evidence().callerWorkload());
    assertThat(result.reservationId()).isEqualTo(f.reservation);
    assertThat(f.owner.commit(f.request, f.request.evidence().callerWorkload())).isEqualTo(result);
    verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).fetchOne(startsWith("SELECT observed < ?"), any(Object[].class));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void retainedReservationReadAcceptsExactFenceAboveOneWithinRemainingBudget() throws Exception {
    Request request =
        requestWithCapacityRearmFence(CapacityAdmissionTestFixture.playerRequest(), 2);
    var f = new Fixture(false, request);
    f.retainedReservationFence = 2;
    f.readOnlyTransaction = true;
    f.readOnlyConnection = true;

    var elapsed = new AtomicLong();
    f.onTransactionStart = () -> elapsed.addAndGet(TimeUnit.SECONDS.toNanos(1));
    try (var caller = controlledDeadline(elapsed)) {
      var result =
          caller.call(() ->
              f.owner.readRetainedAdmissionReservation(
                  request, request.evidence().callerWorkload()));

      assertThat(result.capacityRearmFence()).isEqualTo(2);
      assertThat(result.mutationDigest()).isEqualTo(request.mutationDigest());
    }
    assertThat(f.timeouts).containsExactly(2);
    String timeoutPrefix = "SET LOCAL statement_timeout = ";
    assertThat(f.statementTimeouts)
        .hasSize(2)
        .allSatisfy(sql -> {
          assertThat(sql).startsWith(timeoutPrefix);
          assertThat(Long.parseLong(sql.substring(timeoutPrefix.length()))).isBetween(1L, 900L);
        });
    assertThat(f.setupResponseEvidence).hasSize(6);
    for (int offset : List.of(0, 3)) {
      String network = f.setupResponseEvidence.get(offset);
      assertThat(network).startsWith("network:");
      long networkMillis = Long.parseLong(network.substring("network:".length()));
      assertThat(networkMillis).isBetween(1L, 900L);
      String statement = f.setupResponseEvidence.get(offset + 1);
      String statementPrefix = "statement:" + timeoutPrefix;
      assertThat(statement).startsWith(statementPrefix);
      long statementMillis = Long.parseLong(statement.substring(statementPrefix.length()));
      assertThat(statementMillis).isBetween(1L, networkMillis);
      assertThat(f.setupResponseEvidence.get(offset + 2)).isEqualTo("network:0");
    }
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
    verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void retainedReadDeadlineIncludesBlockedConnectionBorrow(
      boolean readOutcome, boolean cancelCaller) throws Exception {
    var f = new Fixture(false);
    var dataSource = mock(DataSource.class);
    var connection = mock(Connection.class);
    var borrowing = new CountDownLatch(1);
    var allowBorrow = new Semaphore(0);
    var closed = new CountDownLatch(1);
    var marker = Context.<String>key("retained-read-test");
    var borrowerMarker = new AtomicReference<String>();
    when(connection.getAutoCommit()).thenReturn(true);
    when(dataSource.getConnection())
        .thenAnswer(ignored -> {
          borrowerMarker.set(marker.get());
          borrowing.countDown();
          allowBorrow.acquireUninterruptibly();
          return connection;
        });
    doAnswer(
            ignored -> {
              closed.countDown();
              return null;
            })
        .when(connection)
        .close();
    var owner =
        new AccountTenantCapacityOwner(
            f.dsl,
            f.accounts,
            f.memberships,
            f.issuances,
            f.scopes,
            new DataSourceTransactionManager(dataSource),
            f.clock,
            "prod");
    String peer = f.request.evidence().callerWorkload();
    var elapsed = new AtomicLong();
    // Give the retained-read worker time to get scheduled under CI load. For the timeout
    // cases, keep the fake deadline below the owner's five-second cap.
    try (var caller = controlledDeadline(elapsed, cancelCaller ? 5_000 : 3_000)) {
      var invocation =
          new FutureTask<>(() -> {
            caller
                .withValue(marker, "caller")
                .run(() ->
                    assertThatThrownBy(
                            () -> {
                              if (readOutcome) owner.readRetainedAdmissionOutcome(f.request, peer);
                              else owner.readRetainedAdmissionReservation(f.request, peer);
                            })
                        .isInstanceOfSatisfying(
                            AccountTenantCapacityRepository.CapacityException.class,
                            failure ->
                                assertThat(failure.code())
                                    .isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE)));
            return null;
          });
      Thread.ofPlatform().daemon(true).start(invocation);
      try {
        assertThat(borrowing.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(borrowerMarker.get()).isEqualTo("caller");
        if (cancelCaller) {
          assertThat(caller.getDeadline().isExpired()).isFalse();
          assertThat(invocation.isDone()).isFalse();
          caller.cancel(null);
          invocation.get(1, TimeUnit.SECONDS);
          assertThat(caller.getDeadline().isExpired()).isFalse();
        } else {
          // The scheduler never delivers cancellation. The read itself must bound the wait.
          invocation.get(4, TimeUnit.SECONDS);
          assertThat(caller.isCancelled()).isFalse();
        }
        assertThat(closed.getCount()).isEqualTo(1);
      } finally {
        allowBorrow.release();
      }
      assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
      if (!cancelCaller) assertThat(caller.isCancelled()).isFalse();
    }
    verify(connection).rollback();
    verifyNoInteractions(f.dsl, f.accounts, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void failedRetainedAdmissionReadReturnsItsPermitBeforePublishing() {
    var slots = new Semaphore(1);
    var availableAtPublication = new AtomicInteger();
    var result =
        new CompletableFuture<Object>() {
          @Override
          public boolean completeExceptionally(Throwable failure) {
            availableAtPublication.set(slots.availablePermits());
            return super.completeExceptionally(failure);
          }
        };
    var failure = new IllegalStateException("Retained read transaction failed");
    Supplier<Object> transaction =
        () -> {
          throw failure;
        };

    ReflectionTestUtils.invokeMethod(
        AccountTenantCapacityOwner.class,
        "startRetainedAdmissionRead",
        slots,
        Context.ROOT,
        result,
        transaction);

    assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS)).hasCause(failure);
    assertThat(availableAtPublication).hasValue(1);
    assertThat(slots.availablePermits()).isEqualTo(1);
  }

  @Test
  void retainedReservationReadRejectsDifferentFenceWithoutMutation() throws Exception {
    Request request =
        requestWithCapacityRearmFence(CapacityAdmissionTestFixture.playerRequest(), 2);
    var f = new Fixture(false, request);
    f.retainedReservationFence = 3;
    f.readOnlyTransaction = true;
    f.readOnlyConnection = true;

    assertThatThrownBy(() ->
            f.owner.readRetainedAdmissionReservation(request, request.evidence().callerWorkload()))
        .hasMessage("ENTITLEMENT_UNAVAILABLE");

    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
    verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void genericNoAcceptCannotReplayAsQuotaDenial() throws Exception {
    var f = new Fixture(false);
    f.existing = false;
    Record genericRefusal = mock(Record.class);
    UUID decisionId = UUID.randomUUID();
    when(genericRefusal.get("tenant_uuid", UUID.class)).thenReturn(f.request.identity().tenantId());
    when(genericRefusal.get("request_id", UUID.class)).thenReturn(f.request.identity().requestId());
    when(genericRefusal.get("admission_id", UUID.class))
        .thenReturn(f.request.identity().admissionId());
    when(genericRefusal.get("admission_attempt_id", UUID.class))
        .thenReturn(f.request.admissionAttemptId());
    when(genericRefusal.get("mutation_digest", String.class))
        .thenReturn(f.request.mutationDigest());
    when(genericRefusal.get("canonical_payload", byte[].class))
        .thenReturn(CapacityAdmissionDigest.preimage(f.request));
    when(genericRefusal.get("decision", String.class)).thenReturn("NO_ACCEPT");
    when(genericRefusal.get("decision_id", UUID.class)).thenReturn(decisionId);
    when(genericRefusal.get("refusal_code", String.class)).thenReturn(null);
    f.originDecision = genericRefusal;

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.IDEMPOTENCY_CONFLICT));
    verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  private enum InitialDenialPath {
    QUOTA,
    EXPIRES_DURING_MEMBERSHIP_READ,
    SCOPE_ALREADY_ELAPSED,
    DELEGATION_ALREADY_ELAPSED,
    EXPIRES_DURING_SCOPE_QUALIFICATION,
    EXPIRES_DURING_DELEGATION_READ,
    EXPIRES_DURING_USAGE_LOCK,
    EXACT_SCOPE_EXPIRES_WITH_EVALUATION
  }

  @ParameterizedTest
  @EnumSource(InitialDenialPath.class)
  void durableDenialReplaysWithoutConsultingMutableCapacity(InitialDenialPath path)
      throws Exception {
    Failure cause =
        path == InitialDenialPath.QUOTA
            ? Failure.CAPACITY_QUOTA_EXCEEDED
            : Failure.CAPACITY_EVALUATION_EXPIRED;
    var f =
        new Fixture(
            false,
            path == InitialDenialPath.EXACT_SCOPE_EXPIRES_WITH_EVALUATION
                ? qualifiedRequestWithScopeAtEvaluationExpiry(true)
                : qualifiedRequest(true));
    f.existing = false;
    Record genericRefusal = mock(Record.class);
    UUID decisionId = UUID.randomUUID();
    String originLookupSql =
        "SELECT * FROM account_capacity_origin_decisions WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND capacity_rearm_fence = ?";
    String originInsertSql =
        "INSERT INTO account_capacity_origin_decisions (tenant_uuid, request_id, admission_id, capacity_rearm_fence, admission_attempt_id, mutation_digest, canonical_payload, decision, decision_id, refusal_code, evaluation_identity) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
    Object[] originKey = {
      f.request.identity().tenantId(),
      f.request.identity().requestId(),
      f.request.identity().admissionId(),
      f.request.capacityRearmFence()
    };
    doAnswer(
            invocation -> {
              Object[] arguments = (Object[]) invocation.getRawArguments()[1];
              assertThat(arguments).hasSize(4);
              assertThat(arguments[0]).isEqualTo(f.request.identity().tenantId());
              assertThat(arguments[1]).isEqualTo(f.request.identity().requestId());
              assertThat(arguments[2]).isEqualTo(f.request.identity().admissionId());
              assertThat(arguments[3]).isEqualTo(f.request.capacityRearmFence());
              return f.pendingOriginDecision != null ? f.pendingOriginDecision : f.originDecision;
            })
        .when(f.dsl)
        .fetchOne(eq(originLookupSql), any(Object[].class));
    when(genericRefusal.get("tenant_uuid", UUID.class)).thenReturn(f.request.identity().tenantId());
    when(genericRefusal.get("request_id", UUID.class)).thenReturn(f.request.identity().requestId());
    when(genericRefusal.get("admission_id", UUID.class))
        .thenReturn(f.request.identity().admissionId());
    when(genericRefusal.get("admission_attempt_id", UUID.class))
        .thenReturn(f.request.admissionAttemptId());
    when(genericRefusal.get("mutation_digest", String.class))
        .thenReturn(f.request.mutationDigest());
    when(genericRefusal.get("canonical_payload", byte[].class))
        .thenReturn(CapacityAdmissionDigest.preimage(f.request));
    when(genericRefusal.get("decision", String.class)).thenReturn("NO_ACCEPT");
    when(genericRefusal.get("decision_id", UUID.class)).thenReturn(decisionId);
    when(genericRefusal.get("refusal_code", String.class)).thenReturn(cause.name());
    Record usage = mock(Record.class);
    when(usage.get("held_units", Long.class)).thenReturn(f.request.evidence().quota());
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    doAnswer(
            invocation -> {
              Object[] arguments = (Object[]) invocation.getRawArguments()[1];
              assertThat(arguments).hasSize(11);
              assertThat(arguments[0]).isEqualTo(f.request.identity().tenantId());
              assertThat(arguments[1]).isEqualTo(f.request.identity().requestId());
              assertThat(arguments[2]).isEqualTo(f.request.identity().admissionId());
              assertThat(arguments[3]).isEqualTo(f.request.capacityRearmFence());
              assertThat(arguments[4]).isEqualTo(f.request.admissionAttemptId());
              assertThat(arguments[5]).isEqualTo(f.request.mutationDigest());
              assertThat(
                      java.util.Arrays.equals(
                          (byte[]) arguments[6], CapacityAdmissionDigest.preimage(f.request)))
                  .isTrue();
              assertThat(arguments[7]).isEqualTo("NO_ACCEPT");
              assertThat(arguments[8]).isInstanceOf(UUID.class);
              assertThat(arguments[9]).isEqualTo(cause.name());
              assertThat(arguments[10]).isNull();
              when(genericRefusal.get("decision_id", UUID.class)).thenReturn((UUID) arguments[8]);
              f.pendingOriginDecision = genericRefusal;
              return 1;
            })
        .when(f.dsl)
        .execute(eq(originInsertSql), any(Object[].class));
    f.retained = true;
    var exactSources = qualifySources(f);
    Runnable expire =
        () -> {
          when(f.clock.instant()).thenReturn(f.request.evidence().expiresAt());
          f.databaseExpired = true;
        };
    switch (path) {
      case QUOTA -> {}
      case EXPIRES_DURING_MEMBERSHIP_READ -> {
        var player = (TenantCapacityAdmission.PlayerContext) f.request.context();
        var membership = f.memberships.readCurrent(player.accountId(), player.tenantId());
        when(f.memberships.readCurrent(player.accountId(), player.tenantId()))
            .thenAnswer(ignored -> {
              expire.run();
              return membership;
            });
      }
      case SCOPE_ALREADY_ELAPSED -> {
        f.databaseExpired = true;
        var scopeExpiry = Instant.parse(exactSources.scope().connectScopeExpiresAt());
        when(f.clock.instant()).thenReturn(scopeExpiry);
      }
      case DELEGATION_ALREADY_ELAPSED -> markDelegationExpired(f, exactSources.delegation());
      case EXPIRES_DURING_DELEGATION_READ ->
          when(f.issuances.readCurrentCommittedCandidateByJti(
                  CapacityAdmissionTestFixture.DELEGATION_JTI))
              .thenAnswer(ignored -> {
                throw markDelegationExpired(f, exactSources.delegation());
              });
      case EXPIRES_DURING_SCOPE_QUALIFICATION ->
          when(f.scopes.findCanonicalEvidenceByTokenHash(verifiedScopeTokenHash(f.request)))
              .thenAnswer(ignored -> {
                expire.run();
                return Optional.of(exactSources.scope());
              });
      case EXACT_SCOPE_EXPIRES_WITH_EVALUATION -> {
        // The scope and evaluation share one deadline; one PostgreSQL sample at that instant,
        // taken at the decision point, shows both expired.
        f.databaseNow = CapacityAdmissionTestFixture.NOW.plusSeconds(1);
        doAnswer(
                ignored -> {
                  f.databaseNow = f.request.evidence().expiresAt();
                  return usage;
                })
            .when(f.dsl)
            .fetchOne(
                startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
      }
      case EXPIRES_DURING_USAGE_LOCK ->
          doAnswer(
                  ignored -> {
                    expire.run();
                    return usage;
                  })
              .when(f.dsl)
              .fetchOne(
                  startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    }
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              assertThat(failure.code()).isEqualTo(cause);
              assertThat(failure.durableDenialId())
                  .isEqualTo(genericRefusal.get("decision_id", UUID.class));
            });
    assertThat(f.originDecision).isSameAs(genericRefusal);
    assertThat(f.pendingOriginDecision).isNull();
    UUID committedId = genericRefusal.get("decision_id", UUID.class);
    if (path == InitialDenialPath.EXPIRES_DURING_MEMBERSHIP_READ
        || path == InitialDenialPath.SCOPE_ALREADY_ELAPSED
        || path == InitialDenialPath.DELEGATION_ALREADY_ELAPSED) {
      verifyNoInteractions(f.issuances, f.scopes);
    } else {
      verify(f.issuances)
          .readCurrentCommittedCandidateByJti(CapacityAdmissionTestFixture.DELEGATION_JTI);
      verify(f.scopes).findCanonicalEvidenceByTokenHash(verifiedScopeTokenHash(f.request));
    }
    if (path == InitialDenialPath.EXPIRES_DURING_MEMBERSHIP_READ
        || path == InitialDenialPath.SCOPE_ALREADY_ELAPSED
        || path == InitialDenialPath.DELEGATION_ALREADY_ELAPSED) {
      verify(f.dsl, never())
          .fetchOne(
              startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    }
    verify(f.dsl, never())
        .execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class));
    verify(f.dsl, never())
        .execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class));
    verify(f.dsl, times(1)).execute(eq(originInsertSql), any(Object[].class));
    verify(f.dsl, times(3)).fetchOne(eq(originLookupSql), aryEq(originKey));
    when(usage.get("held_units", Long.class)).thenReturn(0L);
    org.mockito.Mockito.clearInvocations(f.dsl, f.accounts, f.memberships, f.issuances, f.scopes);

    // Capacity is now available. Exact retries return the original committed denial.
    for (int retry = 0; retry < 2; retry++) {
      assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
          .isInstanceOfSatisfying(
              AccountTenantCapacityRepository.CapacityException.class,
              failure -> {
                assertThat(failure.code()).isEqualTo(cause);
                assertThat(failure.durableDenialId()).isEqualTo(committedId);
              });
    }
    verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
    // Replay reads only the reservation and the retained origin decision; no evaluation lookup.
    verify(f.dsl, times(2))
        .fetchOne(
            startsWith("SELECT * FROM account_tenant_capacity_reservations "), any(Object[].class));
    verify(f.dsl, times(2)).fetchOne(eq(originLookupSql), aryEq(originKey));
    verify(f.dsl, times(2)).connection(any(ConnectionRunnable.class));
    verifyNoMoreInteractions(f.dsl);
  }

  @Test
  void mismatchedScopeWithLiveDatabaseEvaluationIsUnavailableWithoutWrites() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    var scope = qualifySources(f).scope();
    // The evaluation is live; only the qualified scope differs from the retained one.
    when(scope.scopeDigest()).thenReturn("sha256:" + "f".repeat(64));
    Record usage = mock(Record.class);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void nonCreatingEvidenceWhoseExactScopeExpiresWithItIsStale() throws Exception {
    var f = new Fixture(false, qualifiedRequestWithScopeAtEvaluationExpiry(false));
    f.existing = false;
    f.retained = true;
    var scope = qualifySources(f).scope();
    // Fresh at the first sample; the shared scope and evaluation deadline then passes.
    f.databaseNow = CapacityAdmissionTestFixture.NOW.plusSeconds(1);
    when(f.scopes.findCanonicalEvidenceByTokenHash(verifiedScopeTokenHash(f.request)))
        .thenAnswer(ignored -> {
          f.databaseNow = f.request.evidence().expiresAt();
          return Optional.of(scope);
        });

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void delegationExpiryDuringLiveQualificationRequiresAnExactScope() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    var exactSources = qualifySources(f);
    String scopeTokenHash = verifiedScopeTokenHash(f.request);
    when(f.scopes.findCanonicalEvidenceByTokenHash(scopeTokenHash)).thenReturn(Optional.empty());
    when(f.issuances.readCurrentCommittedCandidateByJti(
            CapacityAdmissionTestFixture.DELEGATION_JTI))
        .thenAnswer(ignored -> {
          throw markDelegationExpired(f, exactSources.delegation());
        });

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.scopes).findCanonicalEvidenceByTokenHash(scopeTokenHash);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void delegationExpiringDuringReadWithDifferentCommitProofDoesNotRetainDenial() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    var exactSources = qualifySources(f);
    when(exactSources.delegation().commitProofSha256()).thenReturn("f".repeat(64));
    when(f.issuances.readCurrentCommittedCandidateByJti(
            CapacityAdmissionTestFixture.DELEGATION_JTI))
        .thenAnswer(ignored -> {
          throw markDelegationExpired(f, exactSources.delegation());
        });

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.issuances)
        .readCurrentCommittedCandidateByJti(CapacityAdmissionTestFixture.DELEGATION_JTI);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  private static CommittedCandidateExpiredException markDelegationExpired(
      Fixture f, CommittedCandidateVerificationData candidate) {
    f.databaseExpired = true;
    Instant tokenExpiry = sourceTokenExpiry(f.request);
    assertThat(tokenExpiry).isAfter(f.request.evidence().expiresAt());
    when(f.clock.instant()).thenReturn(tokenExpiry);
    return new CommittedCandidateExpiredException(candidate);
  }

  @Test
  void unavailableDelegationDuringExpiryDoesNotRetainDenial() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    when(f.issuances.readCurrentCommittedCandidateByJti(
            CapacityAdmissionTestFixture.DELEGATION_JTI))
        .thenAnswer(ignored -> {
          when(f.clock.instant()).thenReturn(f.request.evidence().expiresAt());
          f.databaseExpired = true;
          throw new AccountGameplayDelegationIssuanceRepository.StorageUnavailableException();
        });

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE);
              assertThat(failure.durableDenialId()).isNull();
            });
    verifyNoInteractions(f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void notYetValidExactEvaluationDoesNotRetainDenial() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    f.databaseEarly = true;
    qualifySources(f);

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("CAPACITY_ADMISSION_STALE");
    verify(f.dsl).fetchOne(startsWith("SELECT observed < ?"), any(Object[].class));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
    verifyNoInteractions(f.issuances, f.scopes);
  }

  @Test
  void paidPreCommitValidationSamplesBothClocksWhileFresh() throws Exception {
    Instant cutoff = CapacityAdmissionTestFixture.NOW.plusSeconds(5);
    var f = new Fixture(false, qualifiedRequest(true, cutoff));
    f.originalPaidCutoff = cutoff;
    f.existing = false;
    f.retained = true;
    qualifySources(f);

    Record usage = mock(Record.class);
    when(usage.get("held_units", Long.class)).thenReturn(0L);
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    when(usage.get("usage_revision", Long.class)).thenReturn(1L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    retainOriginThen(f, f.request, "ACCEPTED", () -> {});
    when(f.dsl.execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class)))
        .thenReturn(1);
    when(f.dsl.execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class)))
        .thenAnswer(ignored -> {
          f.pendingReservation = true;
          return 1;
        });
    f.transactions.beforeCommit = () -> org.mockito.Mockito.clearInvocations(f.clock, f.dsl);

    assertThat(f.owner.commit(f.request, f.request.evidence().callerWorkload()).reservationId())
        .isEqualTo(f.reservation);
    assertThat(f.originDecision).isNotNull();
    verify(f.clock).instant();
    verify(f.dsl).fetchOne(startsWith("SELECT observed < ?"), any(Object[].class));
  }

  @Test
  void expiryAtDeferredValidationRollsBackReservationAndDoesNotSupplyDenial() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.databaseRejectsDeferredCommit = true;
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    Record usage = mock(Record.class);
    when(usage.get("held_units", Long.class)).thenReturn(0L);
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    when(usage.get("usage_revision", Long.class)).thenReturn(1L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    retainOriginThen(f, f.request, "ACCEPTED", () -> {});
    when(f.dsl.execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class)))
        .thenReturn(1);
    when(f.dsl.execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class)))
        .thenAnswer(ignored -> {
          f.pendingReservation = true;
          return 1;
        });

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.dsl).execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class));
    verify(f.dsl)
        .execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class));
    assertThat(f.transactionEvents).containsExactly("begin", "deferred-commit", "rollback");
    assertThat(f.originDecision).isNull();
    assertThat(f.pendingReservation).isFalse();
  }

  private enum RearmExpiry {
    EVALUATION_BEFORE_SOURCES,
    DELEGATION_WITH_EVALUATION_DURING_QUALIFICATION,
    CLAIM_AFTER_ACCEPTANCE,
    PAID_RECEIPT_AFTER_ACCEPTANCE,
    CLAIM_DURING_HISTORY_INSERT
  }

  @ParameterizedTest
  @EnumSource(RearmExpiry.class)
  void expiryDuringRearmRollsBackBeforeFenceMutation(RearmExpiry expiry) throws Exception {
    boolean evaluationExpires = expiry == RearmExpiry.EVALUATION_BEFORE_SOURCES;
    boolean delegationExpires =
        expiry == RearmExpiry.DELEGATION_WITH_EVALUATION_DURING_QUALIFICATION;
    boolean stale = evaluationExpires || delegationExpires;
    boolean paidReceiptExpires = expiry == RearmExpiry.PAID_RECEIPT_AFTER_ACCEPTANCE;
    Instant originalPaidCutoff = CapacityAdmissionTestFixture.NOW.plusSeconds(2);
    var f =
        new Fixture(
            false,
            qualifiedRequest(
                true, paidReceiptExpires ? originalPaidCutoff.minusMillis(500) : null));
    if (paidReceiptExpires) f.originalPaidCutoff = originalPaidCutoff;
    f.retained = true;
    var exactSources = qualifySources(f);
    var next =
        new Request(
                f.request.identity(),
                UUID.randomUUID(),
                2,
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                f.request.capacityDelta(),
                null)
            .withDigest();
    Record row =
        java.util.Objects.requireNonNull(
            f.dsl.fetchOne("SELECT * FROM account_tenant_capacity_reservations ", new Object[0]));
    UUID claimOwner = UUID.randomUUID();
    var claimExpiry =
        stale
            ? sourceTokenExpiry(next).plusSeconds(1)
            : paidReceiptExpires
                ? originalPaidCutoff.plusSeconds(10)
                : next.evidence().expiresAt().minusSeconds(1);
    when(row.get("recovery_owner", UUID.class)).thenReturn(claimOwner);
    when(row.get("recovery_claim_fence", Long.class)).thenReturn(7L);
    when(row.get("recovery_claim_expires_at", java.time.OffsetDateTime.class))
        .thenReturn(AccountTenantCapacityRepository.at(claimExpiry));
    when(row.get("execution_status", String.class)).thenReturn("NOT_EXECUTED_AFTER_AUTHORIZATION");
    when(row.get("owner_readback", byte[].class)).thenReturn(new byte[] {1});
    String usageLock =
        "SELECT * FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = ? FOR UPDATE";
    Record usage = mock(Record.class);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith(usageLock), any(Object[].class));
    // Expiry during source qualification is left to the deferred PostgreSQL guard.
    f.databaseExpired = evaluationExpires;
    if (delegationExpires) {
      // The exact delegation and its evaluation expire during qualification: still stale.
      when(f.issuances.readCurrentCommittedCandidateByJti(
              CapacityAdmissionTestFixture.DELEGATION_JTI))
          .thenAnswer(ignored -> {
            throw markDelegationExpired(f, exactSources.delegation());
          });
    }
    if (!stale) {
      retainOriginThen(
          f,
          next,
          "ACCEPTED",
          () -> {
            if (expiry == RearmExpiry.CLAIM_AFTER_ACCEPTANCE) {
              when(f.clock.instant()).thenReturn(claimExpiry);
            } else if (paidReceiptExpires) {
              when(f.clock.instant()).thenReturn(originalPaidCutoff);
            }
          });
    }
    if (expiry == RearmExpiry.CLAIM_DURING_HISTORY_INSERT) {
      when(f.dsl.execute(
              startsWith("INSERT INTO account_tenant_capacity_attempt_history "),
              any(Object[].class)))
          .thenAnswer(ignored -> {
            when(f.clock.instant()).thenReturn(claimExpiry);
            return 1;
          });
    }
    var rearm =
        AccountTenantCapacityOwner.class.getDeclaredMethod(
            "rearm", Request.class, Request.class, UUID.class, long.class);
    rearm.setAccessible(true);
    assertThatThrownBy(() -> rearm.invoke(f.owner, f.request, next, claimOwner, 7L))
        .cause()
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure ->
                assertThat(failure.code())
                    .isEqualTo(
                        stale
                            ? Failure.CAPACITY_ADMISSION_STALE
                            : paidReceiptExpires
                                ? Failure.ENTITLEMENT_UNAVAILABLE
                                : Failure.IDEMPOTENCY_CONFLICT));
    var lockOrder = org.mockito.Mockito.inOrder(f.dsl, f.memberships);
    if (evaluationExpires) {
      verify(f.dsl, never()).fetchOne(startsWith(usageLock), any(Object[].class));
      verifyNoInteractions(f.memberships, f.issuances, f.scopes);
      verify(f.dsl, never())
          .execute(
              startsWith("INSERT INTO account_capacity_origin_decisions "), any(Object[].class));
    } else if (delegationExpires) {
      verify(f.dsl).fetchOne(startsWith(usageLock), any(Object[].class));
      verify(f.dsl, never())
          .execute(
              startsWith("INSERT INTO account_capacity_origin_decisions "), any(Object[].class));
    } else {
      var player = (TenantCapacityAdmission.PlayerContext) next.context();
      lockOrder.verify(f.memberships).readCurrent(player.accountId(), player.tenantId());
      lockOrder.verify(f.dsl).fetchOne(startsWith(usageLock), any(Object[].class));
      lockOrder
          .verify(f.dsl)
          .execute(
              startsWith("INSERT INTO account_capacity_origin_decisions "), any(Object[].class));
    }
    verify(f.dsl, times(expiry == RearmExpiry.CLAIM_DURING_HISTORY_INSERT ? 1 : 0))
        .execute(
            startsWith("INSERT INTO account_tenant_capacity_attempt_history "),
            any(Object[].class));
    verify(f.dsl, never())
        .execute(startsWith("UPDATE account_tenant_capacity_reservations "), any(Object[].class));
    assertThat(f.originDecision).isNull();
    assertThat(f.pendingOriginDecision).isNull();
    assertThat(f.transactionEvents).containsExactly("begin", "rollback");
  }

  private static void retainOriginThen(
      Fixture f, Request request, String decision, Runnable afterWrite) {
    Record retained = mock(Record.class);
    when(retained.get("admission_attempt_id", UUID.class)).thenReturn(request.admissionAttemptId());
    when(retained.get("mutation_digest", String.class)).thenReturn(request.mutationDigest());
    when(retained.get("canonical_payload", byte[].class))
        .thenReturn(CapacityAdmissionDigest.preimage(request));
    when(retained.get("decision", String.class)).thenReturn(decision);
    when(retained.get("evaluation_identity", String.class))
        .thenReturn("ACCEPTED".equals(decision) ? request.evidence().evaluationIdentity() : null);
    when(retained.get("decision_id", UUID.class)).thenReturn(UUID.randomUUID());
    when(retained.get("refusal_code", String.class))
        .thenReturn("NO_ACCEPT".equals(decision) ? "CAPACITY_QUOTA_EXCEEDED" : null);
    when(f.dsl.execute(
            startsWith("INSERT INTO account_capacity_origin_decisions "), any(Object[].class)))
        .thenAnswer(invocation -> {
          f.pendingOriginDecision = retained;
          afterWrite.run();
          return 1;
        });
  }

  @Test
  void rearmRetriesSerializationInFreshTransactionThenRechecksAccount() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    var next =
        new Request(
                f.request.identity(),
                UUID.randomUUID(),
                2,
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                f.request.capacityDelta(),
                null)
            .withDigest();
    var aborted = serializationFailure();
    var lookups = new AtomicInteger();
    when(f.accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
        .thenAnswer(invocation -> {
          f.transactionEvents.add("lookup");
          if (lookups.incrementAndGet() == 1) {
            throw aborted;
          }
          return Optional.empty();
        });
    var rearm =
        AccountTenantCapacityOwner.class.getDeclaredMethod(
            "rearm", Request.class, Request.class, UUID.class, long.class);
    rearm.setAccessible(true);
    assertThatThrownBy(() -> rearm.invoke(f.owner, f.request, next, UUID.randomUUID(), 7L))
        .cause()
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
    assertThat(f.transactionEvents)
        .containsExactly("begin", "lookup", "rollback", "begin", "lookup", "rollback");
    verify(f.accounts, times(2)).findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void repeatedSerializationFailuresRetryAndReplayInAFreshTransaction() throws Exception {
    var f = new Fixture(true);
    f.existing = false;
    var aborted = serializationFailure();
    var abortedAttempts = new AtomicInteger();
    when(f.accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
        .thenAnswer(invocation -> {
          if (abortedAttempts.incrementAndGet() == 2) f.existing = true;
          throw aborted;
        });

    assertThat(f.owner.commit(f.request, f.request.evidence().callerWorkload()).reservationId())
        .isEqualTo(f.reservation);
    verify(f.accounts, times(2)).findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT);
    verify(f.dsl, times(3))
        .fetchOne(
            startsWith("SELECT * FROM account_tenant_capacity_reservations "), any(Object[].class));
    verifyNoInteractions(f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void repeatedSerializationFailuresStopAtTheAttemptLimit() throws Exception {
    var f = new Fixture(true);
    f.existing = false;
    var aborted = serializationFailure();
    when(f.accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
        .thenThrow(aborted);

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isSameAs(aborted);
    verify(f.accounts, times(4)).findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void cancelledCallDoesNotRetryAnAbortedTransaction() throws Exception {
    var f = new Fixture(true);
    f.existing = false;
    var aborted = serializationFailure();
    try (var caller = Context.current().withCancellation()) {
      when(f.accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
          .thenAnswer(invocation -> {
            caller.cancel(null);
            throw aborted;
          });

      caller.run(() ->
          assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
              .isSameAs(aborted));
    }
    verify(f.accounts).findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void retryAttemptsShareTheIncomingDeadlineBudget() throws Exception {
    var f = new Fixture(true);
    f.existing = false;
    var aborted = serializationFailure();
    var elapsed = new AtomicLong();
    // Each aborted attempt spends one controlled second of the caller's 1.9 s budget.
    when(f.accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
        .thenAnswer(ignored -> {
          elapsed.addAndGet(TimeUnit.SECONDS.toNanos(1));
          throw aborted;
        });
    try (var caller = controlledDeadline(elapsed)) {
      caller.run(() ->
          assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
              .isSameAs(aborted));
    }
    // PostgreSQL bounds each attempt by the exact remaining milliseconds; Spring's whole-second
    // timeout is only a backstop. No transaction starts once the budget is spent.
    String timeoutPrefix = "SET LOCAL statement_timeout = ";
    assertThat(
            f.statementTimeouts.stream()
                .map(sql -> {
                  assertThat(sql).startsWith(timeoutPrefix);
                  return Integer.parseInt(sql.substring(timeoutPrefix.length()));
                })
                .toList())
        .satisfiesExactly(
            first -> assertThat(first).isBetween(1_001, 1_900),
            second -> assertThat(second).isBetween(1, 900));
    assertThat(f.timeouts).containsExactly(2, 1);
    verify(f.accounts, times(2)).findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void retainedQueryTimeoutUsesLiveBudgetAtExecutionAndKeepsTighterDriverLimit() throws Exception {
    var elapsed = new AtomicLong();
    var statement = mock(java.sql.PreparedStatement.class);
    var pg = mock(org.postgresql.jdbc.PgStatement.class);
    when(statement.unwrap(org.postgresql.jdbc.PgStatement.class)).thenReturn(pg);
    when(pg.getQueryTimeoutMs()).thenReturn(0L, 250L);
    try (var caller = controlledDeadline(elapsed, 4_000)) {
      assertThatThrownBy(() -> applyRetainedQueryTimeout(null, caller))
          .hasMessage("ENTITLEMENT_UNAVAILABLE");
      // The server-side statement timeout was set while four seconds remained, but its
      // acknowledgement spent three seconds. Set the driver timer on the actual SELECT.
      elapsed.addAndGet(TimeUnit.SECONDS.toNanos(3));
      applyRetainedQueryTimeout(statement, caller);
      verify(pg).setQueryTimeoutMs(1_000);
      applyRetainedQueryTimeout(statement, caller);
      verify(pg).setQueryTimeoutMs(250);

      elapsed.addAndGet(TimeUnit.SECONDS.toNanos(1));
      assertThatThrownBy(() -> applyRetainedQueryTimeout(statement, caller))
          .hasMessage("ENTITLEMENT_UNAVAILABLE");
    }
  }

  @Test
  void transactionDeadlineKeepsEarlierAbsoluteCallerDeadlineAndCapsLaterCallers() throws Exception {
    var earlier = Deadline.after(2, TimeUnit.SECONDS);
    var later = Deadline.after(20, TimeUnit.SECONDS);
    var scheduler = mock(ScheduledExecutorService.class);
    doReturn(mock(ScheduledFuture.class))
        .when(scheduler)
        .schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(), any());
    try (var caller = Context.ROOT.withDeadline(earlier, scheduler)) {
      assertThat(transactionDeadline(caller)).isSameAs(earlier);
    }
    try (var caller = Context.ROOT.withDeadline(later, scheduler)) {
      var before = Deadline.after(5, TimeUnit.SECONDS);
      var cutoff = transactionDeadline(caller);
      var after = Deadline.after(5, TimeUnit.SECONDS);
      assertThat(cutoff.compareTo(before)).isGreaterThanOrEqualTo(0);
      assertThat(cutoff.compareTo(after)).isLessThanOrEqualTo(0);
    }
  }

  @Test
  void transactionDeadlineTranslatesForeignTickerWithoutExtendingItsBudget() {
    var elapsed = new AtomicLong();
    var sampledUpperBound = new AtomicReference<Deadline>();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            if (elapsed.get() != 0) {
              sampledUpperBound.compareAndSet(null, Deadline.after(900, TimeUnit.MILLISECONDS));
            }
            return elapsed.get();
          }
        };
    try (var caller = controlledDeadline(ticker, 1_900)) {
      elapsed.set(TimeUnit.SECONDS.toNanos(1));
      var before = Deadline.after(900, TimeUnit.MILLISECONDS);
      var cutoff = transactionDeadline(caller);
      assertThat(sampledUpperBound.get()).isNotNull();
      assertThat(cutoff.compareTo(before)).isGreaterThanOrEqualTo(0);
      assertThat(cutoff.compareTo(sampledUpperBound.get())).isLessThanOrEqualTo(0);
    }
  }

  private static Deadline transactionDeadline(Context caller) {
    return ReflectionTestUtils.invokeMethod(
        AccountTenantCapacityOwner.class, "transactionDeadline", caller);
  }

  private static void applyRetainedQueryTimeout(
      java.sql.PreparedStatement statement, Context caller) {
    ReflectionTestUtils.invokeMethod(
        AccountTenantCapacityOwner.class,
        "applyRetainedQueryTimeout",
        statement,
        caller,
        caller.getDeadline());
  }

  private static Context.CancellableContext controlledDeadline(AtomicLong elapsed) {
    return controlledDeadline(elapsed, 1900);
  }

  private static Context.CancellableContext controlledDeadline(
      AtomicLong elapsed, long deadlineMillis) {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsed.get();
          }
        };
    return controlledDeadline(ticker, deadlineMillis);
  }

  private static Context.CancellableContext controlledDeadline(
      Deadline.Ticker ticker, long deadlineMillis) {
    // The ticker controls expiration independently of the real-time cancellation callback.
    var scheduler = mock(ScheduledExecutorService.class);
    doReturn(mock(ScheduledFuture.class))
        .when(scheduler)
        .schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(), any());
    return Context.current()
        .withDeadline(Deadline.after(deadlineMillis, TimeUnit.MILLISECONDS, ticker), scheduler);
  }

  private static org.jooq.exception.DataAccessException serializationFailure() {
    return new org.jooq.exception.DataAccessException(
        "concurrent reservation", new SQLException("serialization failure", "40001"));
  }

  @Test
  void changedAttemptOrPayloadOrFenceConflictsBeforeAnyCurrentSourceOrUsageMutation()
      throws Exception {
    var f = new Fixture(false);
    for (Request changed :
        java.util.List.of(
            CapacityAdmissionTestFixture.playerRequest(false),
            new Request(
                    f.request.identity(),
                    UUID.randomUUID(),
                    f.request.capacityRearmFence(),
                    f.request.targetNamespace(),
                    f.request.context(),
                    f.request.operation(),
                    f.request.priorShape(),
                    f.request.requestedShape(),
                    f.request.evidence(),
                    f.request.capacityDelta(),
                    null)
                .withDigest(),
            new Request(
                    f.request.identity(),
                    f.request.admissionAttemptId(),
                    2,
                    f.request.targetNamespace(),
                    f.request.context(),
                    f.request.operation(),
                    f.request.priorShape(),
                    f.request.requestedShape(),
                    f.request.evidence(),
                    f.request.capacityDelta(),
                    null)
                .withDigest(),
            new Request(
                    f.request.identity(),
                    f.request.admissionAttemptId(),
                    f.request.capacityRearmFence(),
                    f.request.targetNamespace(),
                    f.request.context(),
                    f.request.operation(),
                    f.request.priorShape(),
                    new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission
                        .Shape(2, 0, 0),
                    f.request.evidence(),
                    f.request.capacityDelta(),
                    null)
                .withDigest())) {
      assertThatThrownBy(() -> f.owner.commit(changed, changed.evidence().callerWorkload()))
          .hasMessage("IDEMPOTENCY_CONFLICT");
    }
    verifyNoInteractions(f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void matchingContentWithoutAccountRetainedAuthorityCannotCreateUsage() throws Exception {
    var f = new Fixture(false);
    f.existing = false;
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("ENTITLEMENT_UNAVAILABLE");
    verifyNoInteractions(f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void wrongPeerOrAbsentDeltaNeverStartsAccountWork() throws Exception {
    var f = new Fixture(false);
    assertThatThrownBy(
            () -> f.owner.commit(f.request, "spiffe://firemud/ns/prod/sa/world-management-service"))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.PERMISSION_DENIED);
              assertThat(failure.code().toStatusException().getStatus().getCode())
                  .isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
            });
    var absent =
        new Request(
                f.request.identity(),
                f.request.admissionAttemptId(),
                1,
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                null,
                null)
            .withDigest();
    assertThatThrownBy(() -> f.owner.commit(absent, absent.evidence().callerWorkload()))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(f.accounts, f.dsl, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void authenticatedGameSessionCannotSelectWorldOwnerBeforeAccountWork() throws Exception {
    var f = new Fixture(false, CapacityAdmissionTestFixture.worldRequest(1L));
    assertThatThrownBy(() -> f.owner.commit(f.request, CapacityAdmissionTestFixture.PEER))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.PERMISSION_DENIED));
    verifyNoInteractions(f.accounts, f.dsl, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void authenticatedWorldRequestCannotReplayWhileWorldCapacityRemainsHeld() throws Exception {
    var f = new Fixture(false, CapacityAdmissionTestFixture.worldRequest(1L));
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
    verifyNoInteractions(f.accounts, f.dsl, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void wrongTargetNamespaceOrMissingRequestIsInvalidBeforeAccountWork() throws Exception {
    var f = new Fixture(false, CapacityAdmissionTestFixture.playerRequest(), "staging");
    for (String peer :
        java.util.List.of(
            CapacityAdmissionTestFixture.PEER,
            "spiffe://firemud/ns/staging/sa/game-session-service")) {
      assertThatThrownBy(() -> f.owner.commit(f.request, peer))
          .isInstanceOfSatisfying(
              AccountTenantCapacityRepository.CapacityException.class,
              failure -> {
                assertThat(failure.code()).isEqualTo(Failure.INVALID_ARGUMENT);
                assertThat(failure.code().toStatusException().getStatus().getCode())
                    .isEqualTo(io.grpc.Status.Code.INVALID_ARGUMENT);
              });
    }
    assertThatThrownBy(() -> f.owner.commit(null, CapacityAdmissionTestFixture.PEER))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.INVALID_ARGUMENT));
    verifyNoInteractions(f.accounts, f.dsl, f.memberships, f.issuances, f.scopes);
  }

  @Test
  void unretainedNonCreatingEvidenceRemainsUnavailableWithoutAnyUsageWrite() throws Exception {
    var f = new Fixture(false, CapacityAdmissionTestFixture.playerRequest(false));
    f.existing = false;
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("ENTITLEMENT_UNAVAILABLE");
    verifyNoInteractions(f.memberships, f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void exactRetainedNonCreatingEvidenceOutsideWindowIsStale() throws Exception {
    var f = new Fixture(true, qualifiedRequest(false));
    f.existing = false;
    f.retained = true;
    f.databaseExpired = true;
    qualifySources(f);
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("CAPACITY_ADMISSION_STALE");
    verifyNoInteractions(f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void qualifiedNewerBillingCutoffMakesExactRetainedEvaluationStale(boolean expired)
      throws Exception {
    var f = new Fixture(false);
    f.existing = false;
    f.retained = true;
    if (expired) {
      when(f.clock.instant()).thenReturn(f.request.evidence().expiresAt());
      f.databaseExpired = true;
    }
    var current = mock(Snapshot.class);
    var tuple = mock(AuthorityTuple.class);
    var tenant = f.request.identity().tenantId().toString();
    var sequence =
        Long.parseLong((String) f.request.evidence().fields().get("tenantBillingSequence"));
    when(current.membershipExists()).thenReturn(true);
    when(current.membershipLifecycleState()).thenReturn("ACTIVE");
    when(current.gameplayAdmissionAllowed()).thenReturn(true);
    when(current.tenantId()).thenReturn(tenant);
    when(current.authorityTuple()).thenReturn(tuple);
    when(tuple.tenantBillingCutoff())
        .thenReturn(
            Optional.of(
                Map.of(
                    tenant,
                    new TenantBillingCutoff("1", Long.toString(sequence + 1), "billing", "2"))));
    when(f.memberships.readCurrent(
            CapacityAdmissionTestFixture.ACCOUNT, f.request.identity().tenantId()))
        .thenReturn(current);
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("CAPACITY_ADMISSION_STALE");
    verify(f.memberships)
        .readCurrent(CapacityAdmissionTestFixture.ACCOUNT, f.request.identity().tenantId());
    verifyNoInteractions(f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void currentOwnerReadWithoutQualifiedEvidenceIsUnavailable() throws Exception {
    var f = new Fixture(false);
    f.existing = false;
    f.retained = true;
    when(f.memberships.readCurrent(
            CapacityAdmissionTestFixture.ACCOUNT, f.request.identity().tenantId()))
        .thenThrow(new IllegalStateException("Missing committed source"));
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .hasMessage("ENTITLEMENT_UNAVAILABLE");
    verifyNoInteractions(f.issuances, f.scopes);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void exactNonCreatingMissingMembershipReturnsTheTypedBillingRefusal() throws Exception {
    var f = new Fixture(false, CapacityAdmissionTestFixture.playerRequest(false));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    assertThatThrownBy(() -> f.owner.commit(f.request, CapacityAdmissionTestFixture.PEER))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.TENANT_BILLING_BLOCKED);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.issuances)
        .readCurrentCommittedCandidateByJti(CapacityAdmissionTestFixture.DELEGATION_JTI);
    verify(f.scopes).findCanonicalEvidenceByTokenHash(verifiedScopeTokenHash(f.request));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void nonCreatingEvidenceCannotStartRecoveryOrRearmWork() throws Exception {
    var f = new Fixture(false);
    var source =
        mock(
            net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                .ExecutionReadClient.class);
    var recovery =
        new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
            f.owner, f.dsl, source, Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC));
    var denied = CapacityAdmissionTestFixture.playerRequest(false);
    var next =
        new Request(
                denied.identity(),
                UUID.randomUUID(),
                2,
                denied.targetNamespace(),
                denied.context(),
                denied.operation(),
                denied.priorShape(),
                denied.requestedShape(),
                denied.evidence(),
                denied.capacityDelta(),
                null)
            .withDigest();
    assertThatThrownBy(() -> recovery.rearm(f.request, next))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            recovery.reconcile(
                denied,
                net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                    .NoCommitAction.RETAIN_FOR_REARM))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(f.accounts, f.dsl, f.memberships, f.issuances, f.scopes, source);
  }

  @Test
  void attemptAlreadyBoundToAnotherReservationCannotBecomeQuotaDenial() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    Record usage = mock(Record.class);
    when(usage.get("held_units", Long.class)).thenReturn(f.request.evidence().quota());
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    // A retained reservation/history/origin with this attempt but a different outer identity.
    stubRetainedAttemptConflict(f);
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.IDEMPOTENCY_CONFLICT));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void globalAttemptConflictPrecedesFreshOrExpiredNonCreatingEvidence() throws Exception {
    for (boolean expired : new boolean[] {false, true}) {
      var f = new Fixture(false, qualifiedRequest(false));
      f.existing = false;
      f.retained = true;
      when(f.clock.instant())
          .thenReturn(
              expired
                  ? f.request.evidence().expiresAt()
                  : CapacityAdmissionTestFixture.NOW.plusSeconds(1));
      f.databaseExpired = expired;
      stubRetainedAttemptConflict(f);
      assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
          .isInstanceOfSatisfying(
              AccountTenantCapacityRepository.CapacityException.class,
              failure -> assertThat(failure.code()).isEqualTo(Failure.IDEMPOTENCY_CONFLICT));
      verify(f.dsl, never()).execute(anyString(), any(Object[].class));
      verify(f.dsl, never()).fetchOne(startsWith("SELECT observed < ?"), any(Object[].class));
      verifyNoInteractions(f.accounts, f.memberships, f.issuances, f.scopes);
    }
  }

  private static void stubRetainedAttemptConflict(Fixture f) {
    org.mockito.Mockito.doAnswer(
            invocation -> {
              Object[] parameters = (Object[]) invocation.getRawArguments()[1];
              assertThat(parameters[0]).isEqualTo(f.request.admissionAttemptId());
              return mock(Record.class);
            })
        .when(f.dsl)
        .fetchOne(startsWith("SELECT 1 FROM (SELECT tenant_uuid"), any(Object[].class));
  }

  @Test
  void expiryDuringSourceQualificationCannotBecomeBillingRefusal() throws Exception {
    var f = new Fixture(false, qualifiedRequest(false));
    f.existing = false;
    f.retained = true;
    var scope = qualifySources(f).scope();
    var scopeTokenHash = verifiedScopeTokenHash(f.request);
    var now =
        new java.util.concurrent.atomic.AtomicReference<>(
            CapacityAdmissionTestFixture.NOW.plusSeconds(1));
    when(f.clock.instant()).thenAnswer(ignored -> now.get());
    when(f.scopes.findCanonicalEvidenceByTokenHash(scopeTokenHash))
        .thenAnswer(ignored -> {
          now.set(f.request.evidence().expiresAt());
          f.databaseExpired = true;
          return Optional.of(scope);
        });
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE));
    verify(f.issuances)
        .readCurrentCommittedCandidateByJti(CapacityAdmissionTestFixture.DELEGATION_JTI);
    verify(f.scopes).findCanonicalEvidenceByTokenHash(scopeTokenHash);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @SuppressWarnings("unchecked")
  private static Request qualifiedRequest(boolean creating) {
    var original = CapacityAdmissionTestFixture.playerRequest();
    var player = (TenantCapacityAdmission.PlayerContext) original.context();
    var target = (Map<String, Object>) original.evidence().fields().get("target");
    return CapacityAdmissionTestFixture.playerRequestFor(
        player,
        original.identity().admissionId(),
        original.admissionAttemptId(),
        "prod",
        target,
        CapacityAdmissionTestFixture.NOW,
        creating);
  }

  @ParameterizedTest
  @CsvSource({
    "23514, account_tenant_capacity_attempt_freshness, true",
    "23514, unrelated_constraint, false",
    "23505, account_tenant_capacity_attempt_freshness, false"
  })
  void onlyTheNamedDeferredFreshnessViolationMapsToStaleAdmission(
      String sqlState, String constraint, boolean stale) throws Exception {
    var f = new Fixture(true);
    var commitFailure =
        new org.springframework.transaction.TransactionSystemException(
            "Commit refused", postgresConstraintViolation(sqlState, constraint));
    f.transactions.commitFailure = commitFailure;

    var result =
        assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()));
    if (stale) {
      result.isInstanceOfSatisfying(
          AccountTenantCapacityRepository.CapacityException.class,
          failure -> assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE));
    } else {
      result.isSameAs(commitFailure);
    }
  }

  private static PSQLException postgresConstraintViolation(String sqlState, String constraint) {
    var violation = mock(PSQLException.class);
    var diagnostic = mock(ServerErrorMessage.class);
    when(violation.getSQLState()).thenReturn(sqlState);
    when(violation.getServerErrorMessage()).thenReturn(diagnostic);
    when(diagnostic.getConstraint()).thenReturn(constraint);
    return violation;
  }

  @Test
  void applicationTimePastEvaluationExpiryDoesNotOverrideFreshPostgresEvaluation()
      throws Exception {
    var f = new Fixture(false, qualifiedRequest(false));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    when(f.clock.instant()).thenReturn(f.request.evidence().expiresAt());

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.TENANT_BILLING_BLOCKED);
              assertThat(failure.durableDenialId()).isNull();
            });
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
    verify(f.scopes).findCanonicalEvidenceByTokenHash(verifiedScopeTokenHash(f.request));
  }

  @Test
  void expiryDuringOriginRetentionRollsBackAcceptanceButPreservesNoSendDenial() throws Exception {
    for (boolean quotaFull : new boolean[] {false, true}) {
      var f = new Fixture(false, qualifiedRequest(true));
      f.existing = false;
      f.retained = true;
      qualifySources(f);
      Record usage = mock(Record.class);
      when(usage.get("held_units", Long.class))
          .thenReturn(quotaFull ? f.request.evidence().quota() : 0L);
      when(usage.get("used_units", Long.class)).thenReturn(0L);
      org.mockito.Mockito.doReturn(usage)
          .when(f.dsl)
          .fetchOne(
              startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
      retainOriginThen(
          f,
          f.request,
          quotaFull ? "NO_ACCEPT" : "ACCEPTED",
          () -> f.databaseNow = f.request.evidence().expiresAt());

      assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
          .isInstanceOfSatisfying(
              AccountTenantCapacityRepository.CapacityException.class,
              failure -> {
                if (quotaFull) {
                  assertThat(failure.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
                  assertThat(failure.durableDenialId()).isNotNull();
                } else {
                  assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE);
                  assertThat(failure.durableDenialId()).isNull();
                }
              });
      verify(f.dsl)
          .execute(
              startsWith("INSERT INTO account_capacity_origin_decisions "), any(Object[].class));
      verify(f.dsl, never())
          .execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class));
      verify(f.dsl, never())
          .execute(
              startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class));
      if (quotaFull) {
        assertThat(f.originDecision).isNotNull();
      } else {
        assertThat(f.originDecision).isNull();
      }
      assertThat(f.pendingOriginDecision).isNull();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void databaseExpiryBeforeCommitRollsBackReservationButPreservesNoSendDenial(boolean quotaFull)
      throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    Record usage = mock(Record.class);
    when(usage.get("held_units", Long.class))
        .thenReturn(quotaFull ? f.request.evidence().quota() : 0L);
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    when(usage.get("usage_revision", Long.class)).thenReturn(1L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    retainOriginThen(f, f.request, quotaFull ? "NO_ACCEPT" : "ACCEPTED", () -> {});
    when(f.dsl.execute(startsWith("UPDATE account_tenant_capacity_usage "), any(Object[].class)))
        .thenReturn(1);
    when(f.dsl.execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class)))
        .thenAnswer(ignored -> {
          f.pendingReservation = true;
          return 1;
        });
    f.transactions.beforeCommit = () -> f.databaseNow = f.request.evidence().expiresAt();

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code())
                  .isEqualTo(
                      quotaFull
                          ? Failure.CAPACITY_QUOTA_EXCEEDED
                          : Failure.CAPACITY_ADMISSION_STALE);
              if (quotaFull) assertThat(failure.durableDenialId()).isNotNull();
            });
    if (quotaFull) {
      assertThat(f.transactionEvents).containsExactly("begin");
    } else {
      assertThat(f.transactionEvents).containsExactly("begin", "rollback");
    }
    if (quotaFull) {
      assertThat(f.originDecision).isNotNull();
    } else {
      assertThat(f.originDecision).isNull();
    }
    assertThat(f.pendingOriginDecision).isNull();
    assertThat(f.existing).isFalse();
    assertThat(f.pendingReservation).isFalse();
    verify(f.dsl, times(quotaFull ? 0 : 1))
        .execute(
            startsWith("INSERT INTO account_tenant_capacity_reservations "), any(Object[].class));
  }

  @Test
  void applicationExpiryBeforeCommitRollsBackRearm() throws Exception {
    var f = new Fixture(false, qualifiedRequest(true));
    f.retained = true;
    qualifySources(f);
    org.mockito.Mockito.doReturn(mock(Record.class))
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    var cutoff = sourceTokenExpiry(f.request);
    var next =
        new Request(
                f.request.identity(),
                UUID.randomUUID(),
                2,
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                f.request.capacityDelta(),
                null)
            .withDigest();
    Record row =
        java.util.Objects.requireNonNull(
            f.dsl.fetchOne("SELECT * FROM account_tenant_capacity_reservations ", new Object[0]));
    UUID claimOwner = UUID.randomUUID();
    when(row.get("recovery_owner", UUID.class)).thenReturn(claimOwner);
    when(row.get("recovery_claim_fence", Long.class)).thenReturn(7L);
    when(row.get("recovery_claim_expires_at", java.time.OffsetDateTime.class))
        .thenReturn(AccountTenantCapacityRepository.at(cutoff.plusSeconds(10)));
    when(row.get("execution_status", String.class)).thenReturn("NOT_EXECUTED_AFTER_AUTHORIZATION");
    when(row.get("owner_readback", byte[].class)).thenReturn(new byte[] {1});
    retainOriginThen(f, next, "ACCEPTED", () -> {});
    when(f.dsl.execute(
            startsWith("INSERT INTO account_tenant_capacity_attempt_history "),
            any(Object[].class)))
        .thenReturn(1);
    when(f.dsl.execute(
            startsWith("UPDATE account_tenant_capacity_reservations "), any(Object[].class)))
        .thenAnswer(ignored -> {
          var staged = mock(Record.class, org.mockito.AdditionalAnswers.delegatesTo(row));
          org.mockito.Mockito.doReturn(next.admissionAttemptId())
              .when(staged)
              .get("admission_attempt_id", UUID.class);
          org.mockito.Mockito.doReturn(next.capacityRearmFence())
              .when(staged)
              .get("capacity_rearm_fence", Long.class);
          org.mockito.Mockito.doReturn(2L).when(staged).get("reservation_fence", Long.class);
          org.mockito.Mockito.doReturn(next.mutationDigest())
              .when(staged)
              .get("mutation_digest", String.class);
          org.mockito.Mockito.doReturn(CapacityAdmissionDigest.preimage(next))
              .when(staged)
              .get("canonical_payload", byte[].class);
          f.pendingRearm = staged;
          return 1;
        });
    f.transactions.beforeCommit = () -> when(f.clock.instant()).thenReturn(cutoff);

    var rearm =
        AccountTenantCapacityOwner.class.getDeclaredMethod(
            "rearm", Request.class, Request.class, UUID.class, long.class);
    rearm.setAccessible(true);
    assertThatThrownBy(() -> rearm.invoke(f.owner, f.request, next, claimOwner, 7L))
        .hasCauseInstanceOf(AccountTenantCapacityRepository.CapacityException.class)
        .hasRootCauseMessage("ENTITLEMENT_UNAVAILABLE");
    assertThat(f.transactionEvents).containsExactly("begin", "rollback");
    assertThat(f.originDecision).isNull();
    assertThat(f.pendingOriginDecision).isNull();
    verify(f.dsl)
        .execute(startsWith("UPDATE account_tenant_capacity_reservations "), any(Object[].class));
    assertThat(f.pendingRearm).isNull();
    var retained =
        f.dsl.fetchOne("SELECT * FROM account_tenant_capacity_reservations ", new Object[0]);
    assertThat(retained).isSameAs(row);
    assertThat(retained.get("admission_attempt_id", UUID.class))
        .isEqualTo(f.request.admissionAttemptId());
    assertThat(retained.get("capacity_rearm_fence", Long.class))
        .isEqualTo(f.request.capacityRearmFence());
    assertThat(retained.get("reservation_fence", Long.class)).isEqualTo(1L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void databaseExpiryDuringSourceQualificationCannotBecomeBillingRefusal(boolean paid)
      throws Exception {
    Instant paidDatabaseCutoff = CapacityAdmissionTestFixture.NOW.plusSeconds(3);
    var f = new Fixture(false, qualifiedRequest(false, paid ? paidDatabaseCutoff : null));
    f.existing = false;
    f.retained = true;
    if (paid) f.originalPaidCutoff = paidDatabaseCutoff.plusSeconds(5);
    var scope = qualifySources(f).scope();
    var scopeTokenHash = verifiedScopeTokenHash(f.request);
    when(f.scopes.findCanonicalEvidenceByTokenHash(scopeTokenHash))
        .thenAnswer(ignored -> {
          f.databaseNow = f.request.evidence().expiresAt();
          return Optional.of(scope);
        });
    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE));
    verify(f.issuances)
        .readCurrentCommittedCandidateByJti(CapacityAdmissionTestFixture.DELEGATION_JTI);
    verify(f.scopes).findCanonicalEvidenceByTokenHash(scopeTokenHash);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void applicationCutoffDuringSourceQualificationRefusesBeforeFreshCapacityDecision()
      throws Exception {
    var expiresAt = CapacityAdmissionTestFixture.NOW.plusSeconds(2);
    var f = new Fixture(false, qualifiedRequest(true, expiresAt.minusMillis(500)));
    f.existing = false;
    f.retained = true;
    var scope = qualifySources(f).scope();
    var applicationTime = new AtomicReference<>(expiresAt.minusSeconds(1));
    when(f.clock.instant()).thenAnswer(ignored -> applicationTime.get());
    f.originalPaidCutoff = expiresAt;
    var scopeTokenHash = verifiedScopeTokenHash(f.request);
    when(f.scopes.findCanonicalEvidenceByTokenHash(scopeTokenHash))
        .thenAnswer(ignored -> {
          applicationTime.set(expiresAt);
          return Optional.of(scope);
        });

    org.mockito.Mockito.doReturn(mock(Record.class))
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
    verify(f.scopes).findCanonicalEvidenceByTokenHash(scopeTokenHash);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void applicationCutoffWhileRetainingQuotaDenialPreservesNoSendDenial() throws Exception {
    var expiresAt = CapacityAdmissionTestFixture.NOW.plusSeconds(2);
    var f = new Fixture(false, qualifiedRequest(true, expiresAt.minusMillis(500)));
    f.existing = false;
    f.retained = true;
    qualifySources(f);
    var applicationTime = new AtomicReference<>(expiresAt.minusSeconds(1));
    when(f.clock.instant()).thenAnswer(ignored -> applicationTime.get());
    f.originalPaidCutoff = expiresAt;
    var usage = mock(Record.class);
    when(usage.get("held_units", Long.class)).thenReturn(f.request.evidence().quota());
    when(usage.get("used_units", Long.class)).thenReturn(0L);
    org.mockito.Mockito.doReturn(usage)
        .when(f.dsl)
        .fetchOne(startsWith("SELECT * FROM account_tenant_capacity_usage "), any(Object[].class));
    retainOriginThen(f, f.request, "NO_ACCEPT", () -> applicationTime.set(expiresAt));

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> {
              assertThat(failure.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
              assertThat(failure.durableDenialId()).isNotNull();
            });
    verify(f.dsl)
        .execute(
            startsWith("INSERT INTO account_capacity_origin_decisions "),
            eq(f.request.identity().tenantId()),
            eq(f.request.identity().requestId()),
            eq(f.request.identity().admissionId()),
            eq(f.request.capacityRearmFence()),
            eq(f.request.admissionAttemptId()),
            eq(f.request.mutationDigest()),
            any(byte[].class),
            eq("NO_ACCEPT"),
            any(UUID.class),
            eq("CAPACITY_QUOTA_EXCEEDED"),
            org.mockito.ArgumentMatchers.isNull());
    assertThat(applicationTime.get()).isEqualTo(expiresAt);
    assertThat(f.originDecision).isNotNull();
    assertThat(f.pendingOriginDecision).isNull();
  }

  @Test
  void paidEvaluationWithoutOriginalCutoffDoesNotCreateAndAllowsExactReplay() throws Exception {
    var explicitDatabaseCutoff = CapacityAdmissionTestFixture.NOW.plusSeconds(4);
    var f = new Fixture(false, qualifiedRequest(true, explicitDatabaseCutoff));
    f.retained = true;
    f.existing = false;
    qualifySources(f);

    assertThatThrownBy(() -> f.owner.commit(f.request, f.request.evidence().callerWorkload()))
        .isInstanceOfSatisfying(
            AccountTenantCapacityRepository.CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE));
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));

    org.mockito.Mockito.clearInvocations(f.memberships, f.issuances, f.scopes);
    f.existing = true;
    assertThat(f.owner.commit(f.request, f.request.evidence().callerWorkload()).reservationId())
        .isEqualTo(f.reservation);
    verifyNoInteractions(f.memberships, f.issuances, f.scopes);
  }

  @SuppressWarnings("unchecked")
  private static Request qualifiedRequest(boolean creating, Instant databasePaidCutoff) {
    var original = CapacityAdmissionTestFixture.playerRequest();
    var player = (TenantCapacityAdmission.PlayerContext) original.context();
    var target = (Map<String, Object>) original.evidence().fields().get("target");
    var admitted =
        CapacityAdmissionTestFixture.playerRequestFor(
            player,
            original.identity().admissionId(),
            original.admissionAttemptId(),
            "prod",
            target,
            CapacityAdmissionTestFixture.NOW);
    if (creating && databasePaidCutoff == null) return admitted;
    var fields = admitted.evidence().fields();
    var parsed =
        net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence
            .parseCanonical(admitted.evidence().canonicalBytes());
    Map<String, Object> facts = new java.util.LinkedHashMap<>();
    for (String key :
        java.util.List.of(
            "sourceKind",
            "subscriptionStatus",
            "provisioningStatus",
            "gameplayAvailable",
            "allowPublicJoin",
            "allowNewGameplayBindings",
            "allowNewInstanceStarts",
            "quotas",
            "entitlementVersion",
            "tenantBillingSequence",
            "tenantAuthorityGeneration")) {
      facts.put(key, fields.get(key));
    }
    facts.put("allowNewGameplayBindings", creating);
    var sources =
        new java.util.LinkedHashMap<>((Map<String, Object>) fields.get("sourceReferences"));
    if (databasePaidCutoff != null) {
      facts.put("sourceKind", "PAID_HOSTING");
      facts.put("subscriptionStatus", "active");
      sources.put("paidReceiptValidUntil", databasePaidCutoff.toString());
    }
    var evidence =
        net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence
            .fromOwnerEvaluation(
                player.requestId(),
                admitted.evidence().callerWorkload(),
                parsed.verifiedConnectScopeTokenHash(),
                parsed.membershipSource(),
                target,
                facts,
                sources,
                CapacityAdmissionTestFixture.NOW);
    return new Request(
            admitted.identity(),
            admitted.admissionAttemptId(),
            1,
            admitted.targetNamespace(),
            admitted.context(),
            admitted.operation(),
            admitted.priorShape(),
            admitted.requestedShape(),
            TenantCapacityAdmission.Evidence.player(evidence),
            1L,
            null)
        .withDigest();
  }

  private static Request requestWithCapacityRearmFence(Request request, long fence) {
    return new Request(
            request.identity(),
            request.admissionAttemptId(),
            fence,
            request.targetNamespace(),
            request.context(),
            request.operation(),
            request.priorShape(),
            request.requestedShape(),
            request.evidence(),
            request.capacityDelta(),
            null)
        .withDigest();
  }

  /** The exact connect scope expires at the same instant as the capacity evaluation. */
  @SuppressWarnings("unchecked")
  private static Request qualifiedRequestWithScopeAtEvaluationExpiry(boolean creating) {
    var original = CapacityAdmissionTestFixture.playerRequest();
    var player = (TenantCapacityAdmission.PlayerContext) original.context();
    var target =
        new java.util.HashMap<String, Object>(
            (Map<String, Object>) original.evidence().fields().get("target"));
    target.put(
        "connectScopeExpiresAt", qualifiedRequest(creating).evidence().expiresAt().toString());
    var request =
        CapacityAdmissionTestFixture.playerRequestFor(
            player,
            original.identity().admissionId(),
            original.admissionAttemptId(),
            "prod",
            target,
            CapacityAdmissionTestFixture.NOW,
            creating);
    assertThat(
            Instant.parse(
                (String)
                    ((Map<?, ?>) request.evidence().fields().get("target"))
                        .get("connectScopeExpiresAt")))
        .isEqualTo(request.evidence().expiresAt());
    return request;
  }

  private static Instant sourceTokenExpiry(Request request) {
    var source = (Map<?, ?>) request.evidence().fields().get("sourceReferences");
    return Instant.parse((String) source.get("callerTokenExpiresAt"));
  }

  private static String verifiedScopeTokenHash(Request request) {
    return net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence
        .parseCanonical(request.evidence().canonicalBytes())
        .verifiedConnectScopeTokenHash();
  }

  private record QualifiedSources(
      AccountConnectScopeRepository.CanonicalConnectScopeEvidence scope,
      CommittedCandidateVerificationData delegation) {}

  private static QualifiedSources qualifySources(Fixture f) {
    var player = (TenantCapacityAdmission.PlayerContext) f.request.context();
    var parsed =
        net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence
            .parseCanonical(f.request.evidence().canonicalBytes());
    when(f.memberships.readCurrent(player.accountId(), player.tenantId()))
        .thenReturn(parsed.membershipSource());
    var source = (Map<?, ?>) f.request.evidence().fields().get("sourceReferences");
    var issuance =
        mock(CommittedCandidateVerificationData.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    when(issuance.identity().accountId()).thenReturn(player.accountId());
    when(issuance.identity().callerWorkload()).thenReturn(f.request.evidence().callerWorkload());
    when(issuance.identity().callerContextId())
        .thenReturn(UUID.fromString((String) source.get("callerContextId")));
    when(issuance.identity().operationId())
        .thenReturn(UUID.fromString((String) source.get("callerOperationId")));
    when(issuance.identity().notBeforeEpochSecond())
        .thenReturn(CapacityAdmissionTestFixture.NOW.minusSeconds(60).getEpochSecond());
    when(issuance.identity().expiresAtEpochSecond())
        .thenReturn(sourceTokenExpiry(f.request).getEpochSecond());
    when(issuance.tokenSha256()).thenReturn((String) source.get("callerTokenSha256"));
    when(issuance.canonicalRegistryRecordSha256())
        .thenReturn((String) source.get("callerRegistryRecordSha256"));
    when(issuance.commitProofSha256()).thenReturn((String) source.get("callerCommitProofSha256"));
    var delegationJti = UUID.fromString((String) source.get("callerTokenJti"));
    when(issuance.identity().tokenJti()).thenReturn(delegationJti);
    when(f.issuances.readCurrentCommittedCandidateByJti(delegationJti))
        .thenReturn(Optional.of(issuance));
    var scope = mock(AccountConnectScopeRepository.CanonicalConnectScopeEvidence.class);
    when(scope.accountUuid()).thenReturn(player.accountId());
    when(scope.tenantUuid()).thenReturn(player.tenantId());
    when(scope.scopeDigest()).thenReturn((String) source.get("scopeDigest"));
    when(scope.gameInstanceUuid()).thenReturn(player.gameInstanceId());
    when(scope.playableStateNamespaceUuid()).thenReturn(player.playableStateNamespaceId());
    when(scope.realmId()).thenReturn(player.realmId());
    when(scope.playableStateScope()).thenReturn(player.playableStateScope());
    var target = (Map<?, ?>) f.request.evidence().fields().get("target");
    when(scope.connectScopeExpiresAt()).thenReturn((String) target.get("connectScopeExpiresAt"));
    when(f.scopes.findCanonicalEvidenceByTokenHash(parsed.verifiedConnectScopeTokenHash()))
        .thenReturn(Optional.of(scope));
    return new QualifiedSources(scope, issuance);
  }

  private static final class Fixture {
    private final List<String> transactionEvents = new ArrayList<>();
    private final List<Integer> timeouts = new ArrayList<>();
    private final List<String> statementTimeouts = new ArrayList<>();
    private final List<String> setupResponseEvidence = new ArrayList<>();
    private int connectionNetworkTimeout;
    private final DSLContext dsl = mock(DSLContext.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final AccountCanonicalRuntimeMembershipSnapshotRepository memberships =
        mock(AccountCanonicalRuntimeMembershipSnapshotRepository.class);
    private final AccountGameplayDelegationIssuanceRepository issuances =
        mock(AccountGameplayDelegationIssuanceRepository.class);
    private final AccountConnectScopeRepository scopes = mock(AccountConnectScopeRepository.class);
    private final Clock clock = mock(Clock.class);
    private final Request request;
    private final UUID reservation = UUID.randomUUID();
    private final AccountTenantCapacityOwner owner;
    private final ControlledTransactions transactions = new ControlledTransactions(this);
    private Instant originalPaidCutoff;
    private boolean existing = true;
    private boolean retained;
    private boolean databaseEarly;
    // When set, each PostgreSQL sample derives all flags from this one instant and its bounds.
    private Instant databaseNow;
    private boolean databaseExpired;
    private boolean databaseRejectsDeferredCommit;
    private boolean pendingReservation;
    private Record pendingRearm;
    private Record committedRearm;
    private long retainedReservationFence = 1;
    private boolean readOnlyTransaction;
    private boolean readOnlyConnection;
    private Runnable onTransactionStart = () -> {};
    private Record originDecision;
    private Record pendingOriginDecision;

    private Fixture(boolean expired) throws Exception {
      this(expired, CapacityAdmissionTestFixture.playerRequest());
    }

    private Fixture(boolean expired, Request request) throws Exception {
      this(expired, request, "prod");
    }

    private Fixture(boolean expired, Request request, String namespace) throws Exception {
      this.request = request;
      when(clock.instant())
          .thenReturn(CapacityAdmissionTestFixture.NOW.plusSeconds(expired ? 60 : 1));
      when(accounts.findByAccountUuidForUpdate(CapacityAdmissionTestFixture.ACCOUNT))
          .thenReturn(Optional.of(new Account()));
      // Statement handling is answered by the mocks, so the test opens no JDBC resource.
      java.sql.Statement statement =
          mock(
              java.sql.Statement.class,
              invocation -> {
                if (invocation.getMethod().getName().equals("execute")) {
                  String sql = invocation.getArgument(0);
                  statementTimeouts.add(sql);
                  if (readOnlyConnection) {
                    setupResponseEvidence.add("statement:" + sql);
                  }
                }
                return org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation);
              });
      Connection connection =
          mock(
              Connection.class,
              invocation ->
                  switch (invocation.getMethod().getName()) {
                    case "createStatement" -> statement;
                    case "isReadOnly" -> readOnlyConnection;
                    case "getNetworkTimeout" -> connectionNetworkTimeout;
                    case "setNetworkTimeout" -> {
                      connectionNetworkTimeout = invocation.getArgument(1);
                      setupResponseEvidence.add("network:" + connectionNetworkTimeout);
                      yield null;
                    }
                    default -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation);
                  });
      when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_SERIALIZABLE);
      doAnswer(
              invocation -> {
                invocation.getArgument(0, ConnectionRunnable.class).run(connection);
                return null;
              })
          .when(dsl)
          .connection(any(ConnectionRunnable.class));
      Record row = mock(Record.class);
      when(row.get("tenant_uuid", UUID.class)).thenReturn(request.identity().tenantId());
      when(row.get("request_id", UUID.class)).thenReturn(request.identity().requestId());
      when(row.get("admission_id", UUID.class)).thenReturn(request.identity().admissionId());
      when(row.get("admission_attempt_id", UUID.class)).thenReturn(request.admissionAttemptId());
      when(row.get("reservation_id", UUID.class)).thenReturn(reservation);
      when(row.get("capacity_rearm_fence", Long.class))
          .thenAnswer(ignored -> retainedReservationFence);
      when(row.get("reservation_fence", Long.class)).thenReturn(1L);
      when(row.get("mutation_digest", String.class)).thenReturn(request.mutationDigest());
      when(row.get("canonical_payload", byte[].class))
          .thenReturn(CapacityAdmissionDigest.preimage(request));
      when(row.get("caller_workload", String.class))
          .thenReturn(request.evidence().callerWorkload());
      when(row.get("evaluation_identity", String.class))
          .thenReturn(request.evidence().evaluationIdentity());
      when(row.get("expires_at", java.time.OffsetDateTime.class))
          .thenReturn(AccountTenantCapacityRepository.at(request.evidence().expiresAt()));
      when(row.get("state", String.class)).thenReturn("RESERVED");
      Record evaluation = mock(Record.class);
      when(evaluation.get("snapshot_identity", String.class))
          .thenReturn(request.evidence().snapshotIdentity());
      var evidence = request.evidence();
      when(evaluation.get("tenant_uuid", UUID.class)).thenReturn(evidence.tenantId());
      when(evaluation.get("caller_workload", String.class)).thenReturn(evidence.callerWorkload());
      when(evaluation.get("owner_service", String.class)).thenReturn(evidence.owner().service());
      when(evaluation.get("canonical_evidence", byte[].class))
          .thenReturn(evidence.canonicalBytes());
      when(evaluation.get("evaluated_at", java.time.OffsetDateTime.class))
          .thenReturn(AccountTenantCapacityRepository.at(evidence.evaluatedAt()));
      when(evaluation.get("expires_at", java.time.OffsetDateTime.class))
          .thenReturn(AccountTenantCapacityRepository.at(evidence.expiresAt()));
      var queryConfiguration = mock(org.jooq.Configuration.class);
      when(dsl.configuration()).thenReturn(queryConfiguration);
      when(queryConfiguration.deriveAppending(any(org.jooq.ExecuteListener.class)))
          .thenReturn(queryConfiguration);
      when(queryConfiguration.dsl()).thenReturn(dsl);
      when(evaluation.get("original_paid_cutoff", java.time.OffsetDateTime.class))
          .thenAnswer(ignored ->
              originalPaidCutoff == null
                  ? null
                  : AccountTenantCapacityRepository.at(originalPaidCutoff));
      when(dsl.fetchOne(anyString(), any(Object[].class)))
          .thenAnswer(invocation -> {
            String sql = invocation.getArgument(0, String.class);
            if (sql.startsWith("SELECT * FROM account_tenant_capacity_reservations ")) {
              if (pendingRearm != null) return pendingRearm;
              if (committedRearm != null) return committedRearm;
              return existing || pendingReservation ? row : null;
            }
            if (sql.startsWith("SELECT 1 FROM (SELECT tenant_uuid")) return null;
            if (sql.startsWith("SELECT * FROM account_capacity_origin_decisions "))
              return pendingOriginDecision != null ? pendingOriginDecision : originDecision;
            if (sql.startsWith(
                "SELECT snapshot_identity FROM account_tenant_capacity_evaluations "))
              return evaluation;
            if (sql.startsWith("SELECT * FROM account_tenant_capacity_evaluations "))
              return retained ? evaluation : null;
            if (sql.startsWith("SELECT observed < ?")) {
              // One PostgreSQL sample; scope expiry is observable only when a bound is passed.
              Object[] bounds = (Object[]) invocation.getRawArguments()[1];
              boolean scopeBound = bounds.length > 2 && bounds[2] != null;
              Instant sample = databaseNow;
              boolean early =
                  sample == null
                      ? databaseEarly
                      : sample.isBefore(((java.time.OffsetDateTime) bounds[0]).toInstant());
              boolean lifetimeExpired =
                  sample == null
                      ? databaseExpired
                      : !sample.isBefore(((java.time.OffsetDateTime) bounds[1]).toInstant());
              boolean scope =
                  scopeBound
                      && sample != null
                      && !sample.isBefore(((java.time.OffsetDateTime) bounds[2]).toInstant());
              return mock(
                  Record.class,
                  read ->
                      read.getArguments().length == 0
                          ? null
                          : switch (read.getArguments()[0].toString()) {
                            case "early" -> early;
                            case "expired" -> lifetimeExpired;
                            case "scope_elapsed" -> scope;
                            default -> throw new AssertionError(read.getArgument(0));
                          });
            }
            throw new AssertionError(sql);
          });
      owner =
          new AccountTenantCapacityOwner(
              dsl, accounts, memberships, issuances, scopes, transactions, clock, namespace);
    }
  }

  private static final class ControlledTransactions implements PlatformTransactionManager {
    private final Fixture fixture;
    private Runnable beforeCommit = () -> {};
    private RuntimeException commitFailure;

    private ControlledTransactions(Fixture fixture) {
      this.fixture = fixture;
    }

    @Override
    public TransactionStatus getTransaction(
        @org.jspecify.annotations.Nullable TransactionDefinition definition) {
      assertThat(definition).isNotNull();
      assertThat(definition.getIsolationLevel())
          .isEqualTo(
              fixture.readOnlyTransaction
                  ? TransactionDefinition.ISOLATION_REPEATABLE_READ
                  : TransactionDefinition.ISOLATION_SERIALIZABLE);
      assertThat(definition.getPropagationBehavior())
          .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      assertThat(definition.getTimeout()).isBetween(1, 5);
      fixture.timeouts.add(definition.getTimeout());
      assertThat(definition.isReadOnly()).isEqualTo(fixture.readOnlyTransaction);
      fixture.transactionEvents.add("begin");
      fixture.onTransactionStart.run();
      fixture.pendingOriginDecision = null;
      TransactionSynchronizationManager.setActualTransactionActive(true);
      TransactionSynchronizationManager.initSynchronization();
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(fixture.readOnlyTransaction);
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) {
      try {
        beforeCommit.run();
        TransactionSynchronizationUtils.triggerBeforeCommit(
            TransactionSynchronizationManager.isCurrentTransactionReadOnly());
      } catch (RuntimeException | Error refusal) {
        rollback(status);
        throw refusal;
      }
      if (commitFailure != null) {
        rollback(status);
        throw commitFailure;
      }
      if (fixture.databaseRejectsDeferredCommit) {
        fixture.transactionEvents.add("deferred-commit");
        rollback(status);
        throw new org.springframework.transaction.TransactionSystemException(
            "Deferred transaction validation failed",
            postgresConstraintViolation("23514", "account_tenant_capacity_attempt_freshness"));
      }
      if (fixture.pendingOriginDecision != null)
        fixture.originDecision = fixture.pendingOriginDecision;
      fixture.pendingOriginDecision = null;
      if (fixture.pendingRearm != null) fixture.committedRearm = fixture.pendingRearm;
      fixture.pendingRearm = null;
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Override
    public void rollback(TransactionStatus status) {
      fixture.transactionEvents.add("rollback");
      fixture.pendingReservation = false;
      fixture.pendingRearm = null;
      fixture.pendingOriginDecision = null;
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }
  }
}
