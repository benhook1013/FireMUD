package net.firedevops.firemud.accountservice.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.Any;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionRequest;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.CapacityException;
import net.firedevops.firemud.accountservice.security.AccountTenantCapacityWorkloadGuard;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.jooq.ConnectionRunnable;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controlled handler and owner SQL-path tests, not physical database or mTLS proof. */
class AccountTenantCapacityGrpcServiceTest {
  /** A fixed attempt ID that differs from {@link CapacityAdmissionTestFixture#ATTEMPT}. */
  private static final UUID WRONG_ATTEMPT_ID =
      UUID.fromString("5a5a5a5a-5a5a-4a5a-8a5a-5a5a5a5a5a5a");

  private enum RetainedEvidence {
    EXACT_QUOTA_DENIAL,
    EXACT_EXPIRY_DENIAL,
    ABSENT,
    ACCEPTED,
    MATCHING_RESERVATION,
    GENERIC_NO_ACCEPT,
    WRONG_ATTEMPT,
    WRONG_DIGEST,
    WRONG_FINGERPRINT,
    WRITABLE_CONNECTION,
    AUTOCOMMIT_CONNECTION
  }

  private enum RetainedReservation {
    EXACT_POSITIVE,
    EXACT_RELEASED,
    EXPIRED_BEFORE_EVALUATION,
    ABSENT,
    MISMATCHED_POSITIVE,
    MISMATCHED_ATTEMPT,
    MISMATCHED_CANONICAL_PAYLOAD,
    WRITABLE_CONNECTION,
    AUTOCOMMIT_CONNECTION
  }

  @Test
  void malformedWireAndStructurallyInvalidRequestsRefuseBeforeOwner() {
    var valid =
        TenantCapacityAdmissionGrpcCodec.toRequest(CapacityAdmissionTestFixture.playerRequest());
    for (var wire :
        new CommitTenantCapacityAdmissionRequest[] {
          null,
          CommitTenantCapacityAdmissionRequest.getDefaultInstance(),
          valid.toBuilder().setCapacityDelta(0).build()
        }) {
      try (var guards = authenticatedCaller()) {
        AccountTenantCapacityOwner owner = mock();
        StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();

        new AccountTenantCapacityGrpcService(owner, "prod")
            .commitTenantCapacityAdmission(wire, observer);

        assertFailure(observer, Failure.INVALID_ARGUMENT);
        verifyNoInteractions(owner);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("ownerEvidenceFailures")
  void unexpectedOwnerFailuresAreSanitizedInternal(RuntimeException cause) {
    var request = CapacityAdmissionTestFixture.playerRequest();
    try (var guards = authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      when(owner.commit(request, CapacityAdmissionTestFixture.PEER)).thenThrow(cause);
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();

      new AccountTenantCapacityGrpcService(owner, "prod")
          .commitTenantCapacityAdmission(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);

      assertFailure(observer, Failure.INTERNAL);
      verify(owner).commit(request, CapacityAdmissionTestFixture.PEER);
    }
  }

  @Test
  void quotaExceptionRequiresDurableDecisionIdentity() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> {
              throw new CapacityException(Failure.CAPACITY_QUOTA_EXCEEDED);
            })
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void invalidDomainRefusalIsSanitizedInternal() {
    // Noncreating evidence cannot authorize a quota refusal, even with a decision UUID.
    var request = CapacityAdmissionTestFixture.playerRequest(false);
    try (var guards = authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      when(owner.commit(request, CapacityAdmissionTestFixture.PEER))
          .thenThrow(
              new CapacityException(Failure.CAPACITY_QUOTA_EXCEEDED, java.util.UUID.randomUUID()));
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .commitTenantCapacityAdmission(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
      assertFailure(observer, Failure.INTERNAL);
      verify(owner).commit(request, CapacityAdmissionTestFixture.PEER);
    }
  }

  @ParameterizedTest
  @MethodSource("ownerUnavailableFailures")
  void unavailableOwnerFailureKeepsItsPublicNonOkStatus(RuntimeException failure) {
    var request = CapacityAdmissionTestFixture.playerRequest();
    try (var guards = authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      when(owner.commit(request, CapacityAdmissionTestFixture.PEER)).thenThrow(failure);
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .commitTenantCapacityAdmission(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
      assertFailure(observer, Failure.ENTITLEMENT_UNAVAILABLE);
    }
  }

  @Test
  void producedBillingDenialReturnsAnExactTypedResponse() {
    Failure code = Failure.TENANT_BILLING_BLOCKED;
    var request = CapacityAdmissionTestFixture.playerRequest(false);
    try (var guards = authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      when(owner.commit(request, CapacityAdmissionTestFixture.PEER))
          .thenThrow(new CapacityException(code));
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .commitTenantCapacityAdmission(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
      var response = ArgumentCaptor.forClass(CommitTenantCapacityAdmissionResponse.class);
      var ordered = inOrder(observer);
      ordered.verify(observer).onNext(response.capture());
      assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response.getValue()))
          .contains(new Refusal(code, null));
      ordered.verify(observer).onCompleted();
      verify(observer, never()).onError(any());
      verifyNoMoreInteractions(observer);
    }
  }

  @Test
  void retainedQuotaDenialCarriesTheExactAccountDecision() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var decisionId = UUID.randomUUID();
    try (var guards = authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      when(owner.commit(request, CapacityAdmissionTestFixture.PEER))
          .thenThrow(new CapacityException(Failure.CAPACITY_QUOTA_EXCEEDED, decisionId));
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .commitTenantCapacityAdmission(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
      var response = ArgumentCaptor.forClass(CommitTenantCapacityAdmissionResponse.class);
      var ordered = inOrder(observer);
      ordered.verify(observer).onNext(response.capture());
      assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response.getValue()))
          .contains(new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, decisionId));
      ordered.verify(observer).onCompleted();
      verify(observer, never()).onError(any());
      verifyNoMoreInteractions(observer);
    }
  }

  @Test
  void ambientSqlScopeBlocksTheDenialReadAsAPrecondition() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var peer = request.evidence().callerWorkload();
    try (var guards = retainedAdmissionOutcomeReader(peer)) {
      AccountTenantCapacityOwner owner = mock();
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        new AccountTenantCapacityGrpcService(owner, "prod")
            .readTenantCapacityAdmissionOutcome(
                TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(observer).onError(error.capture());
      // Retrying inside the same SQL scope cannot succeed, so this is not UNAVAILABLE.
      assertThat(StatusProto.fromThrowable(error.getValue()))
          .isEqualTo(
              StatusProto.fromThrowable(
                  Failure.ENTITLEMENT_UNAVAILABLE.toStatusException(
                      Status.Code.FAILED_PRECONDITION)));
      verifyNoMoreInteractions(observer);
      verifyNoInteractions(owner);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void completionCallbackFailureDoesNotSignalAnotherTerminalEvent(boolean readDenial) {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    var peer = request.evidence().callerWorkload();
    var decisionId = UUID.randomUUID();
    var completionFailure = new IllegalStateException("Controlled completion callback failure");
    try (var guards = readDenial ? retainedAdmissionOutcomeReader(peer) : authenticatedCaller()) {
      AccountTenantCapacityOwner owner = mock();
      if (readDenial) {
        when(owner.readRetainedAdmissionOutcome(request, peer))
            .thenReturn(
                new AccountTenantCapacityOwner.AdmissionOutcome(
                    null, new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, decisionId)));
      } else {
        when(owner.commit(request, peer))
            .thenThrow(new CapacityException(Failure.CAPACITY_QUOTA_EXCEEDED, decisionId));
      }
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      doThrow(completionFailure).when(observer).onCompleted();
      var service = new AccountTenantCapacityGrpcService(owner, "prod");

      assertThatThrownBy(
              () -> {
                if (readDenial) {
                  service.readTenantCapacityAdmissionOutcome(wire, observer);
                } else {
                  service.commitTenantCapacityAdmission(wire, observer);
                }
              })
          .isSameAs(completionFailure);

      var ordered = inOrder(observer);
      ordered.verify(observer).onNext(any());
      ordered.verify(observer).onCompleted();
      verifyNoMoreInteractions(observer);
    }
  }

  @ParameterizedTest
  @EnumSource(RetainedEvidence.class)
  void retainedOutcomeReadUsesOnlyExactReadOnlyQueries(RetainedEvidence evidence) throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var decisionId = UUID.randomUUID();
    var expectedCode =
        evidence == RetainedEvidence.EXACT_EXPIRY_DENIAL
            ? Failure.CAPACITY_EVALUATION_EXPIRED
            : Failure.CAPACITY_QUOTA_EXCEEDED;
    Object[] key = {
      request.identity().tenantId(),
      request.identity().requestId(),
      request.identity().admissionId(),
      request.capacityRearmFence()
    };
    DSLContext dsl = mock();
    DSLContext retainedDsl = stubRetainedQueryConfiguration(dsl);
    Statement statement = mock();
    Connection connection =
        mock(
            Connection.class,
            invocation ->
                invocation.getMethod().getName().equals("createStatement")
                    ? statement
                    : RETURNS_DEFAULTS.answer(invocation));
    when(connection.isReadOnly()).thenReturn(evidence != RetainedEvidence.WRITABLE_CONNECTION);
    when(connection.getAutoCommit()).thenReturn(evidence == RetainedEvidence.AUTOCOMMIT_CONNECTION);
    doAnswer(
            invocation -> {
              invocation.getArgument(0, ConnectionRunnable.class).run(connection);
              return null;
            })
        .when(dsl)
        .connection(any(ConnectionRunnable.class));
    boolean accepted =
        evidence == RetainedEvidence.ACCEPTED || evidence == RetainedEvidence.MATCHING_RESERVATION;
    Record row = evidence == RetainedEvidence.ABSENT ? null : mock(Record.class);
    if (row != null) {
      when(row.get("admission_attempt_id", UUID.class))
          .thenReturn(
              evidence == RetainedEvidence.WRONG_ATTEMPT
                  ? WRONG_ATTEMPT_ID
                  : request.admissionAttemptId());
      when(row.get("mutation_digest", String.class))
          .thenReturn(
              evidence == RetainedEvidence.WRONG_DIGEST
                  ? "0".repeat(64)
                  : request.mutationDigest());
      when(row.get("canonical_payload", byte[].class))
          .thenReturn(
              evidence == RetainedEvidence.WRONG_FINGERPRINT
                  ? new byte[] {0}
                  : CapacityAdmissionDigest.preimage(request));
      when(row.get("decision_id", UUID.class)).thenReturn(decisionId);
      when(row.get("decision", String.class)).thenReturn(accepted ? "ACCEPTED" : "NO_ACCEPT");
      when(row.get("evaluation_identity", String.class))
          .thenReturn(accepted ? request.evidence().evaluationIdentity() : null);
      when(row.get("refusal_code", String.class))
          .thenReturn(
              accepted || evidence == RetainedEvidence.GENERIC_NO_ACCEPT
                  ? null
                  : expectedCode.name());
    }
    UUID reservationId = UUID.randomUUID();
    String evaluationIdentity = request.evidence().evaluationIdentity();
    String snapshotIdentity = request.evidence().snapshotIdentity();
    if (evidence == RetainedEvidence.MATCHING_RESERVATION) {
      Record reservation = mock(Record.class);
      when(reservation.get("mutation_digest", String.class)).thenReturn(request.mutationDigest());
      when(reservation.get("admission_attempt_id", UUID.class))
          .thenReturn(request.admissionAttemptId());
      when(reservation.get("capacity_rearm_fence", Long.class)).thenReturn(1L);
      when(reservation.get("canonical_payload", byte[].class))
          .thenReturn(CapacityAdmissionDigest.preimage(request));
      when(reservation.get("caller_workload", String.class))
          .thenReturn(request.evidence().callerWorkload());
      when(reservation.get("tenant_uuid", UUID.class)).thenReturn(request.identity().tenantId());
      when(reservation.get("request_id", UUID.class)).thenReturn(request.identity().requestId());
      when(reservation.get("admission_id", UUID.class))
          .thenReturn(request.identity().admissionId());
      when(reservation.get("reservation_id", UUID.class)).thenReturn(reservationId);
      when(reservation.get("reservation_fence", Long.class)).thenReturn(3L);
      when(reservation.get("expires_at", java.time.OffsetDateTime.class))
          .thenReturn(
              java.time.OffsetDateTime.ofInstant(
                  request.evidence().expiresAt(), java.time.ZoneOffset.UTC));
      when(reservation.get("state", String.class)).thenReturn("RESERVED");
      when(reservation.get("evaluation_identity", String.class)).thenReturn(evaluationIdentity);
      Record evaluation = mock(Record.class);
      when(evaluation.get("snapshot_identity", String.class)).thenReturn(snapshotIdentity);
      when(retainedDsl.fetchOne(
              "SELECT * FROM account_tenant_capacity_reservations WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
              request.identity().tenantId(),
              request.identity().requestId(),
              request.identity().admissionId()))
          .thenReturn(reservation);
      when(retainedDsl.fetchOne(
              "SELECT snapshot_identity FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
              evaluationIdentity))
          .thenReturn(evaluation);
    }
    String sql =
        "SELECT * FROM account_capacity_origin_decisions WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND capacity_rearm_fence = ?";
    when(retainedDsl.fetchOne(sql, key))
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
          return row;
        });
    PlatformTransactionManager transactions = mock();
    Runnable endReadTransaction =
        () -> {
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
          TransactionSynchronizationManager.setActualTransactionActive(false);
        };
    doAnswer(
            invocation -> {
              endReadTransaction.run();
              return null;
            })
        .when(transactions)
        .commit(any());
    doAnswer(
            invocation -> {
              endReadTransaction.run();
              return null;
            })
        .when(transactions)
        .rollback(any());
    when(transactions.getTransaction(any(TransactionDefinition.class)))
        .thenAnswer(invocation -> {
          var definition = invocation.getArgument(0, TransactionDefinition.class);
          assertThat(definition.getPropagationBehavior())
              .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
          assertThat(definition.getIsolationLevel())
              .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
          assertThat(definition.getTimeout()).isEqualTo(5);
          assertThat(definition.isReadOnly()).isTrue();
          TransactionSynchronizationManager.setActualTransactionActive(true);
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
          return new SimpleTransactionStatus();
        });
    AccountRepository accounts = mock();
    AccountCanonicalRuntimeMembershipSnapshotRepository memberships = mock();
    AccountGameplayDelegationIssuanceRepository issuances = mock();
    AccountConnectScopeRepository scopes = mock();
    Clock clock = mock();
    var owner =
        new AccountTenantCapacityOwner(
            dsl, accounts, memberships, issuances, scopes, transactions, clock, "prod");
    StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(observer)
        .onNext(any());
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(observer)
        .onCompleted();
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
                  .isFalse();
              return null;
            })
        .when(observer)
        .onError(any());
    try (var guards = retainedAdmissionOutcomeReader(CapacityAdmissionTestFixture.PEER)) {
      new AccountTenantCapacityGrpcService(owner, "prod")
          .readTenantCapacityAdmissionOutcome(
              TenantCapacityAdmissionGrpcCodec.toRequest(request), observer);
    } finally {
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    if (evidence == RetainedEvidence.MATCHING_RESERVATION) {
      var response = ArgumentCaptor.forClass(CommitTenantCapacityAdmissionResponse.class);
      var ordered = inOrder(observer);
      ordered.verify(observer).onNext(response.capture());
      var result = TenantCapacityAdmissionGrpcCodec.requireResponse(request, response.getValue());
      assertThat(result.identity()).isEqualTo(request.identity());
      assertThat(result.admissionAttemptId()).isEqualTo(request.admissionAttemptId());
      assertThat(result.mutationDigest()).isEqualTo(request.mutationDigest());
      assertThat(result.reservationId()).isEqualTo(reservationId);
      assertThat(result.reservationFence()).isEqualTo(3L);
      assertThat(result.state())
          .isEqualTo(
              net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                  .RESERVED);
      assertThat(result.snapshotIdentity()).isEqualTo(snapshotIdentity);
      assertThat(result.evaluationIdentity()).isEqualTo(evaluationIdentity);
      ordered.verify(observer).onCompleted();
    } else if (evidence == RetainedEvidence.EXACT_QUOTA_DENIAL
        || evidence == RetainedEvidence.EXACT_EXPIRY_DENIAL) {
      var response = ArgumentCaptor.forClass(CommitTenantCapacityAdmissionResponse.class);
      var ordered = inOrder(observer);
      ordered.verify(observer).onNext(response.capture());
      assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response.getValue()))
          .contains(new Refusal(expectedCode, decisionId));
      ordered.verify(observer).onCompleted();
    } else {
      assertFailure(observer, Failure.ENTITLEMENT_UNAVAILABLE);
    }
    verifyNoMoreInteractions(observer);
    boolean readsReservation =
        accepted
            || evidence == RetainedEvidence.EXACT_QUOTA_DENIAL
            || evidence == RetainedEvidence.EXACT_EXPIRY_DENIAL
            || evidence == RetainedEvidence.GENERIC_NO_ACCEPT;
    int statementBudgets =
        evidence == RetainedEvidence.MATCHING_RESERVATION ? 3 : readsReservation ? 2 : 1;
    verify(dsl, org.mockito.Mockito.times(statementBudgets))
        .connection(any(ConnectionRunnable.class));
    if (evidence == RetainedEvidence.WRITABLE_CONNECTION
        || evidence == RetainedEvidence.AUTOCOMMIT_CONNECTION) {
      verify(retainedDsl, never()).fetchOne(sql, key);
      verifyNoInteractions(statement);
    } else {
      var orderedSql = inOrder(statement, retainedDsl);
      orderedSql
          .verify(statement)
          .execute(
              org.mockito.ArgumentMatchers.matches("SET LOCAL statement_timeout = [1-9][0-9]*"));
      orderedSql.verify(retainedDsl).fetchOne(sql, key);
      if (readsReservation) {
        orderedSql
            .verify(statement)
            .execute(
                org.mockito.ArgumentMatchers.matches("SET LOCAL statement_timeout = [1-9][0-9]*"));
        orderedSql
            .verify(retainedDsl)
            .fetchOne(
                "SELECT * FROM account_tenant_capacity_reservations WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId());
      }
      if (evidence == RetainedEvidence.MATCHING_RESERVATION) {
        orderedSql
            .verify(statement)
            .execute(
                org.mockito.ArgumentMatchers.matches("SET LOCAL statement_timeout = [1-9][0-9]*"));
        orderedSql
            .verify(retainedDsl)
            .fetchOne(
                "SELECT snapshot_identity FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
                evaluationIdentity);
      }
    }
    verify(dsl).configuration();
    verifyNoMoreInteractions(dsl, retainedDsl);
    verifyNoInteractions(accounts, memberships, issuances, scopes, clock);
  }

  @Test
  void quotaDenialReadRejectsWrongCallerBindingAndMalformedOriginalBeforeOwner() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    AccountTenantCapacityOwner owner = mock();
    try (var guards =
        retainedAdmissionOutcomeReader("spiffe://firemud/ns/prod/sa/world-management-service")) {
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .readTenantCapacityAdmissionOutcome(wire, observer);
      assertFailure(observer, Failure.PERMISSION_DENIED);
    }
    try (var guards = retainedAdmissionOutcomeReader(CapacityAdmissionTestFixture.PEER)) {
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .readTenantCapacityAdmissionOutcome(
              wire.toBuilder().setCapacityDelta(0).build(), observer);
      assertFailure(observer, Failure.INVALID_ARGUMENT);
    }
    verifyNoInteractions(owner);
  }

  @Test
  void admissionReservationReadRejectsWrongCallerBindingAndMalformedOriginalBeforeOwner() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    AccountTenantCapacityOwner owner = mock();
    try (var guards =
        retainedAdmissionReservationReader(
            "spiffe://firemud/ns/prod/sa/world-management-service")) {
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .readTenantCapacityAdmissionReservation(wire, observer);
      assertFailure(observer, Failure.PERMISSION_DENIED);
    }
    try (var guards = retainedAdmissionReservationReader(CapacityAdmissionTestFixture.PEER)) {
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
      new AccountTenantCapacityGrpcService(owner, "prod")
          .readTenantCapacityAdmissionReservation(
              wire.toBuilder().setCapacityDelta(0).build(), observer);
      assertFailure(observer, Failure.INVALID_ARGUMENT);
    }
    verifyNoInteractions(owner);
  }

  @ParameterizedTest
  @EnumSource(RetainedReservation.class)
  void admissionReservationReadReturnsOnlyAnExactRetainedReservation(
      RetainedReservation retainedReservation) throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    DSLContext dsl = mock();
    DSLContext retainedDsl = stubRetainedQueryConfiguration(dsl);
    Statement statement = mock();
    Connection connection =
        mock(
            Connection.class,
            invocation ->
                "createStatement".equals(invocation.getMethod().getName())
                    ? statement
                    : RETURNS_DEFAULTS.answer(invocation));
    boolean connectionRejected =
        retainedReservation == RetainedReservation.WRITABLE_CONNECTION
            || retainedReservation == RetainedReservation.AUTOCOMMIT_CONNECTION;
    boolean expiredBeforeEvaluation =
        retainedReservation == RetainedReservation.EXPIRED_BEFORE_EVALUATION;
    when(connection.isReadOnly())
        .thenReturn(retainedReservation != RetainedReservation.WRITABLE_CONNECTION);
    when(connection.getAutoCommit())
        .thenReturn(retainedReservation == RetainedReservation.AUTOCOMMIT_CONNECTION);
    doAnswer(
            invocation -> {
              invocation.getArgument(0, ConnectionRunnable.class).run(connection);
              return null;
            })
        .when(dsl)
        .connection(any(ConnectionRunnable.class));

    String reservationSql =
        "SELECT * FROM account_tenant_capacity_reservations WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?";
    Object[] reservationKey = {
      request.identity().tenantId(),
      request.identity().requestId(),
      request.identity().admissionId()
    };
    UUID expectedReservationId = UUID.randomUUID();
    boolean exactReservation =
        retainedReservation == RetainedReservation.EXACT_POSITIVE
            || retainedReservation == RetainedReservation.EXACT_RELEASED;
    var expectedState =
        retainedReservation == RetainedReservation.EXACT_RELEASED
            ? TenantCapacityAdmission.State.RELEASED
            : TenantCapacityAdmission.State.RESERVED;
    Record reservation = null;
    if (exactReservation
        || expiredBeforeEvaluation
        || retainedReservation == RetainedReservation.MISMATCHED_POSITIVE
        || retainedReservation == RetainedReservation.MISMATCHED_ATTEMPT
        || retainedReservation == RetainedReservation.MISMATCHED_CANONICAL_PAYLOAD) {
      reservation = mock(Record.class);
      when(reservation.get("mutation_digest", String.class))
          .thenReturn(
              retainedReservation == RetainedReservation.MISMATCHED_POSITIVE
                  ? CapacityAdmissionTestFixture.playerRequest(false).mutationDigest()
                  : request.mutationDigest());
      when(reservation.get("admission_attempt_id", UUID.class))
          .thenReturn(
              retainedReservation == RetainedReservation.MISMATCHED_ATTEMPT
                  ? WRONG_ATTEMPT_ID
                  : request.admissionAttemptId());
      when(reservation.get("capacity_rearm_fence", Long.class))
          .thenReturn(request.capacityRearmFence());
      when(reservation.get("canonical_payload", byte[].class))
          .thenReturn(
              retainedReservation == RetainedReservation.MISMATCHED_CANONICAL_PAYLOAD
                  ? CapacityAdmissionDigest.preimage(
                      CapacityAdmissionTestFixture.playerRequest(false))
                  : CapacityAdmissionDigest.preimage(request));
      when(reservation.get("caller_workload", String.class))
          .thenReturn(request.evidence().callerWorkload());
      when(reservation.get("tenant_uuid", UUID.class)).thenReturn(request.identity().tenantId());
      when(reservation.get("request_id", UUID.class)).thenReturn(request.identity().requestId());
      when(reservation.get("admission_id", UUID.class))
          .thenReturn(request.identity().admissionId());
      when(reservation.get("reservation_id", UUID.class)).thenReturn(expectedReservationId);
      when(reservation.get("reservation_fence", Long.class)).thenReturn(1L);
      when(reservation.get("expires_at", OffsetDateTime.class))
          .thenReturn(
              request
                  .evidence()
                  .expiresAt()
                  .truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                  .atOffset(java.time.ZoneOffset.UTC));
      when(reservation.get("state", String.class)).thenReturn(expectedState.name());
      when(reservation.get("evaluation_identity", String.class))
          .thenReturn(request.evidence().evaluationIdentity());
    }
    var elapsedNanos = new java.util.concurrent.atomic.AtomicLong();
    var ticker =
        new io.grpc.Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsedNanos.get();
          }
        };
    Runnable requireActiveReadOnlyTransaction =
        () -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
        };
    Record reservationResult = reservation;
    when(retainedDsl.fetchOne(reservationSql, reservationKey))
        .thenAnswer(ignored -> {
          requireActiveReadOnlyTransaction.run();
          elapsedNanos.addAndGet(
              java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                  expiredBeforeEvaluation ? 4_000 : 750));
          return reservationResult;
        });

    String evaluationSql =
        "SELECT snapshot_identity FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?";
    Record evaluation = mock(Record.class);
    when(evaluation.get("snapshot_identity", String.class))
        .thenReturn(request.evidence().snapshotIdentity());
    when(retainedDsl.fetchOne(evaluationSql, request.evidence().evaluationIdentity()))
        .thenAnswer(ignored -> {
          requireActiveReadOnlyTransaction.run();
          return evaluation;
        });

    PlatformTransactionManager transactions = mock();
    var rolledBack = new CountDownLatch(1);
    boolean gateCommit = retainedReservation == RetainedReservation.EXACT_POSITIVE;
    var commitEntered = new CountDownLatch(1);
    var releaseCommit = new CountDownLatch(1);
    var responseStarted = new CountDownLatch(1);
    Runnable endReadTransaction =
        () -> {
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
          TransactionSynchronizationManager.setActualTransactionActive(false);
        };
    doAnswer(
            invocation -> {
              try {
                if (gateCommit) {
                  commitEntered.countDown();
                  assertThat(releaseCommit.await(3, TimeUnit.SECONDS)).isTrue();
                }
              } finally {
                endReadTransaction.run();
              }
              return null;
            })
        .when(transactions)
        .commit(any());
    doAnswer(
            invocation -> {
              endReadTransaction.run();
              rolledBack.countDown();
              return null;
            })
        .when(transactions)
        .rollback(any());
    when(transactions.getTransaction(any(TransactionDefinition.class)))
        .thenAnswer(invocation -> {
          var definition = invocation.getArgument(0, TransactionDefinition.class);
          assertThat(definition.getPropagationBehavior())
              .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
          assertThat(definition.getTimeout()).isPositive().isLessThanOrEqualTo(4);
          assertThat(definition.isReadOnly()).isTrue();
          TransactionSynchronizationManager.setActualTransactionActive(true);
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
          return new SimpleTransactionStatus();
        });
    var owner =
        new AccountTenantCapacityOwner(
            dsl,
            mock(AccountRepository.class),
            mock(AccountCanonicalRuntimeMembershipSnapshotRepository.class),
            mock(AccountGameplayDelegationIssuanceRepository.class),
            mock(AccountConnectScopeRepository.class),
            transactions,
            mock(Clock.class),
            "prod");
    StreamObserver<CommitTenantCapacityAdmissionResponse> observer = mock();
    doAnswer(
            invocation -> {
              responseStarted.countDown();
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(observer)
        .onNext(any());
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(observer)
        .onCompleted();
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
                  .isFalse();
              return null;
            })
        .when(observer)
        .onError(any());
    var scheduler = mock(java.util.concurrent.ScheduledExecutorService.class);
    doReturn(mock(java.util.concurrent.ScheduledFuture.class))
        .when(scheduler)
        .schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(), any());
    Runnable readReservation =
        () -> {
          try (var caller =
                  io.grpc.Context.current()
                      .withDeadline(
                          io.grpc.Deadline.after(4, TimeUnit.SECONDS, ticker), scheduler);
              var guards = retainedAdmissionReservationReader(CapacityAdmissionTestFixture.PEER)) {
            caller.run(() ->
                new AccountTenantCapacityGrpcService(owner, "prod")
                    .readTenantCapacityAdmissionReservation(
                        TenantCapacityAdmissionGrpcCodec.toRequest(request), observer));
          } finally {
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
            TransactionSynchronizationManager.setActualTransactionActive(false);
          }
        };
    if (gateCommit) {
      var response = CompletableFuture.runAsync(readReservation);
      try {
        assertThat(commitEntered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(responseStarted.await(100, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(response.isDone()).isFalse();
      } finally {
        releaseCommit.countDown();
      }
      response.get(2, TimeUnit.SECONDS);
    } else {
      readReservation.run();
    }

    if (exactReservation) {
      var response = ArgumentCaptor.forClass(CommitTenantCapacityAdmissionResponse.class);
      var ordered = inOrder(transactions, observer);
      ordered.verify(transactions).commit(any());
      ordered.verify(observer).onNext(response.capture());
      var result = TenantCapacityAdmissionGrpcCodec.requireResponse(request, response.getValue());
      assertThat(result.identity()).isEqualTo(request.identity());
      assertThat(result.admissionAttemptId()).isEqualTo(request.admissionAttemptId());
      assertThat(result.capacityRearmFence()).isEqualTo(request.capacityRearmFence());
      assertThat(result.mutationDigest()).isEqualTo(request.mutationDigest());
      assertThat(result.reservationId()).isEqualTo(expectedReservationId);
      assertThat(result.reservationFence()).isEqualTo(1L);
      assertThat(result.expiresAt())
          .isEqualTo(
              request.evidence().expiresAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
      assertThat(result.state()).isEqualTo(expectedState);
      assertThat(result.snapshotIdentity()).isEqualTo(request.evidence().snapshotIdentity());
      assertThat(result.evaluationIdentity()).isEqualTo(request.evidence().evaluationIdentity());
      ordered.verify(observer).onCompleted();
      verify(retainedDsl).fetchOne(evaluationSql, request.evidence().evaluationIdentity());
    } else {
      assertFailure(observer, Failure.ENTITLEMENT_UNAVAILABLE);
    }
    if (expiredBeforeEvaluation) {
      assertThat(rolledBack.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      verify(transactions).rollback(any());
      verify(transactions, never()).commit(any());
      verify(retainedDsl, never()).fetchOne(evaluationSql, request.evidence().evaluationIdentity());
    }
    int expectedConnections = reservation == null || expiredBeforeEvaluation ? 1 : 2;
    verify(dsl, times(expectedConnections)).connection(any(ConnectionRunnable.class));
    if (connectionRejected) {
      verify(retainedDsl, never()).fetchOne(reservationSql, reservationKey);
      verifyNoInteractions(statement);
    } else {
      var orderedSql = inOrder(statement, retainedDsl);
      var statementTimeouts = ArgumentCaptor.forClass(String.class);
      orderedSql.verify(statement).execute(statementTimeouts.capture());
      orderedSql.verify(retainedDsl).fetchOne(reservationSql, reservationKey);
      if (expectedConnections == 2) {
        orderedSql.verify(statement).execute(statementTimeouts.capture());
        if (exactReservation) {
          orderedSql
              .verify(retainedDsl)
              .fetchOne(evaluationSql, request.evidence().evaluationIdentity());
        }
      }
      String timeoutPrefix = "SET LOCAL statement_timeout = ";
      var timeouts = statementTimeouts.getAllValues();
      assertThat(timeouts)
          .hasSize(expectedConnections)
          .allSatisfy(timeout -> assertThat(timeout).startsWith(timeoutPrefix));
      long first = Long.parseLong(timeouts.getFirst().substring(timeoutPrefix.length()));
      assertThat(first).isPositive().isLessThanOrEqualTo(4_000L);
      if (expectedConnections == 2) {
        long second = Long.parseLong(timeouts.get(1).substring(timeoutPrefix.length()));
        assertThat(second).isPositive().isLessThanOrEqualTo(Math.min(first, 3_250L));
      }
      verify(statement, times(expectedConnections)).close();
      verifyNoMoreInteractions(statement);
    }
    var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
    verify(transactions).getTransaction(definition.capture());
    assertThat(definition.getValue().getIsolationLevel())
        .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    verifyNoMoreInteractions(observer);
    verify(dsl).configuration();
    verifyNoMoreInteractions(dsl, retainedDsl);
  }

  private static DSLContext stubRetainedQueryConfiguration(DSLContext dsl) {
    var configuration = mock(org.jooq.Configuration.class);
    var retainedDsl = mock(DSLContext.class);
    when(dsl.configuration()).thenReturn(configuration);
    when(configuration.deriveAppending(any(org.jooq.ExecuteListener.class)))
        .thenReturn(configuration);
    when(configuration.dsl()).thenReturn(retainedDsl);
    return retainedDsl;
  }

  private static Stream<RuntimeException> ownerUnavailableFailures() {
    return Stream.of(
        new CapacityException(Failure.ENTITLEMENT_UNAVAILABLE),
        new org.jooq.exception.DataAccessException(
            "Controlled retained refusal failure",
            new java.sql.SQLException("constraint", "23514")),
        new org.springframework.dao.DataAccessResourceFailureException(
            "Controlled storage failure"),
        new org.springframework.transaction.TransactionSystemException(
            "Controlled transaction failure"));
  }

  private static Stream<RuntimeException> ownerEvidenceFailures() {
    return Stream.of(
        new NumberFormatException("Controlled retained billing parse failure"),
        new IllegalArgumentException("Controlled retained enum or evidence parse failure"),
        new ArithmeticException("Controlled retained arithmetic failure"));
  }

  private static MockedConstruction<AccountTenantCapacityWorkloadGuard> authenticatedCaller() {
    return mockConstruction(
        AccountTenantCapacityWorkloadGuard.class,
        (guard, context) ->
            when(guard.requireAuthenticatedCaller()).thenReturn(CapacityAdmissionTestFixture.PEER));
  }

  private static MockedConstruction<AccountTenantCapacityWorkloadGuard>
      retainedAdmissionOutcomeReader(String peer) {
    return mockConstruction(
        AccountTenantCapacityWorkloadGuard.class,
        (guard, context) -> {
          when(guard.requireAdmissionOutcomeReader()).thenReturn(peer);
          when(guard.requireAdmissionReservationReader())
              .thenThrow(Status.UNAUTHENTICATED.asRuntimeException());
        });
  }

  private static MockedConstruction<AccountTenantCapacityWorkloadGuard>
      retainedAdmissionReservationReader(String peer) {
    return mockConstruction(
        AccountTenantCapacityWorkloadGuard.class,
        (guard, context) -> {
          when(guard.requireAdmissionReservationReader()).thenReturn(peer);
          when(guard.requireAdmissionOutcomeReader())
              .thenThrow(Status.UNAUTHENTICATED.asRuntimeException());
        });
  }

  private static void assertFailure(
      StreamObserver<CommitTenantCapacityAdmissionResponse> observer, Failure expected) {
    var error = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(error.capture());
    var expectedFailure = expected.toStatusException();
    if (expected == Failure.ENTITLEMENT_UNAVAILABLE) {
      assertThat(Status.fromThrowable(error.getValue()).getCode())
          .isEqualTo(Status.Code.UNAVAILABLE);
      var status = StatusProto.fromThrowable(error.getValue());
      assertThat(status.getDetailsList())
          .containsExactly(
              Any.pack(
                  ErrorDetail.newBuilder()
                      .setCode("ENTITLEMENT_UNAVAILABLE")
                      .setMessage(status.getMessage())
                      .build()));
    }
    if (expected == Failure.INTERNAL) {
      // Pin the transport code independently of the shared codec's mapping.
      assertThat(Status.fromThrowable(error.getValue()).getCode()).isEqualTo(Status.Code.INTERNAL);
    }
    assertThat(Status.fromThrowable(error.getValue()).getCode())
        .isEqualTo(expectedFailure.getStatus().getCode());
    // The transport description stays fixed too, so no exception text leaks there.
    assertThat(Status.fromThrowable(error.getValue()).getDescription())
        .isEqualTo(expectedFailure.getStatus().getDescription());
    assertThat(StatusProto.fromThrowable(error.getValue()))
        .isEqualTo(StatusProto.fromThrowable(expectedFailure));
    assertThat(error.getValue().getCause()).isNull();
    verify(observer, never()).onNext(any());
    verify(observer, never()).onCompleted();
  }
}
