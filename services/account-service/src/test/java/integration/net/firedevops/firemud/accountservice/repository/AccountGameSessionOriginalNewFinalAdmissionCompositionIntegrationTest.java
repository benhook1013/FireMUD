package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import net.firedevops.firemud.account.v1.AuthenticateRequest;
import net.firedevops.firemud.account.v1.AuthenticateResponse;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.account.v1.GameplayLoginSourceContext;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.accountservice.client.AccountOriginalNewFinalAdmissionGrpcReadClient;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.dto.AccountGameplayTokenIdentityFence.SourceKind;
import net.firedevops.firemud.accountservice.dto.AccountGameplayTokenIdentityFence.TokenIdentity;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.accountservice.dto.InitialGameplayLoginResult;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationResponseEnvelopeRepository.CallerIdentity;
import net.firedevops.firemud.accountservice.repository.AccountOriginalNewBoundGameplayIssuanceRepository.Genesis;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionLeaseManualFactory;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationRedisClient.ActiveRegistryReadback;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeKeyring;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredential;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation.Permit;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecutionReadGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manual actual-owner final NEW composition, not default registration or public gameplay proof.
 * Real Account recovered LOGIN issuance passes GS signature/aggregate verification and actual
 * journal/INITIAL owners; its initial response delivery is controlled, not an Authenticate network
 * test. Actual Account lease, credential and confirmation receivers, concrete bidirectional mTLS
 * clients, GS protected final reader, physical indexes/region/final CAS and both SQL owners
 * compose. Test PKI, Account signer/materializer/JWKS custody, upstream published target and
 * World/Entity responses, issuer checkpoint and signed incarnation observations remain controlled
 * inputs. Recreated coordinator/Account owners retain the actual original region owner's private
 * grant.
 */
@Execution(ExecutionMode.SAME_THREAD)
@SuppressWarnings("resource")
class AccountGameSessionOriginalNewFinalAdmissionCompositionIntegrationTest {
  private static final String GS = "spiffe://firemud/ns/test/sa/game-session-service";
  private static final String ACCOUNT = "spiffe://firemud/ns/test/sa/account-service";
  private static final Clock CLOCK = Clock.systemUTC();
  private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
  private static final String FAULT_FUNCTION = "actual_final_test_fail_confirmation";
  private static final String FAULT_TRIGGER = "actual_final_test_confirmation_fault";
  private static final String FAULT_SEQUENCE = "actual_final_test_confirmation_calls";
  private static final String ACCOUNT_SCHEMA =
      AccountPostgresIntegrationFixture.FORK_CURRENT_SCHEMA;
  private static List<Map<String, Object>> accountTemplateHistory;
  private static LoopbackMtlsTestPki.Pki pki;
  private final AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest accountFixtures =
      new AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest();
  @TempDir Path temporaryDirectory;
  // An actual Account authority advance needs the Account's canonical role source.
  private boolean canonicalRoleBirth;
  private String namespace = "test";

  @BeforeAll
  static void startFixtures(@TempDir Path classTemporaryDirectory) throws Exception {
    accountTemplateHistory = AccountPostgresIntegrationFixture.prepareForkCurrentTemplate();
    // Sessions use the fixed workload identities with their own PEM files, key/trust managers,
    // channels, and servers.
    pki =
        LoopbackMtlsTestPki.createWithDirectSignedLeafRead(
            Files.createTempDirectory(classTemporaryDirectory, "actual-final-pki-"),
            "Actual final composition test CA",
            new LoopbackMtlsTestPki.IdentitySpec("account", ACCOUNT, true),
            new LoopbackMtlsTestPki.IdentitySpec("gs", GS, true),
            new LoopbackMtlsTestPki.IdentitySpec("account-client", ACCOUNT, false),
            new LoopbackMtlsTestPki.IdentitySpec("gs-client", GS, false),
            new LoopbackMtlsTestPki.IdentitySpec("dev-account", workload("account-service"), true),
            new LoopbackMtlsTestPki.IdentitySpec("dev-gs", workload("game-session-service"), true),
            new LoopbackMtlsTestPki.IdentitySpec(
                "dev-account-client", workload("account-service"), false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "dev-gs-client", workload("game-session-service"), false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "dev-world-client", workload("world-management-service"), false));
  }

  private static String workload(String service) {
    return "spiffe://firemud/ns/playable-dev/sa/" + service;
  }

  private LoopbackMtlsTestPki.Identity identity(String name) {
    return pki.identity("test".equals(namespace) ? name : "dev-" + name);
  }

  private String caller() {
    return "test".equals(namespace) ? GS : workload("game-session-service");
  }

  /** The same composition where ordinary PLAY and the settlement of its expired attempts run. */
  private Session playableDevSession() throws Exception {
    namespace = "playable-dev";
    accountFixtures.namespace = namespace;
    return new Session(CLOCK, 2, 4, true);
  }

  @Test
  void clonedAccountDatabasesRetainMigrationHistoryAndIsolateCommittedState() {
    assertThat(accountTemplateHistory).isNotEmpty();
    var first = AccountPostgresIntegrationFixture.checkoutForkCurrentDatabase();
    AccountPostgresIntegrationFixture.OwnedDatabase second;
    try (first) {
      var firstSource = first.dataSource(ACCOUNT_SCHEMA);
      var firstSql = new JdbcTemplate(firstSource);
      String firstName = firstSql.queryForObject("SELECT current_database()", String.class);
      assertThat(firstSql.queryForObject("SELECT pg_is_in_recovery()", Boolean.class)).isFalse();
      assertThat(firstSql.queryForObject("SHOW fsync", String.class)).isEqualTo("on");
      assertThat(firstSql.queryForObject("SHOW synchronous_commit", String.class)).isEqualTo("on");
      assertThat(AccountPostgresIntegrationFixture.migrationHistory(firstSource))
          .isEqualTo(accountTemplateHistory);
      firstSql.execute("CREATE SEQUENCE account_template_isolation_probe");
      assertThat(
              firstSql.queryForObject(
                  "SELECT nextval('account_template_isolation_probe')", Long.class))
          .isEqualTo(1L);

      second = AccountPostgresIntegrationFixture.checkoutForkCurrentDatabase();
      try (second) {
        var secondSource = second.dataSource(ACCOUNT_SCHEMA);
        var secondSql = new JdbcTemplate(secondSource);
        String secondName = secondSql.queryForObject("SELECT current_database()", String.class);
        assertThat(secondName).isNotEqualTo(firstName);
        assertThat(AccountPostgresIntegrationFixture.migrationHistory(secondSource))
            .isEqualTo(accountTemplateHistory);
        assertThat(
                secondSql.queryForObject(
                    "SELECT to_regclass('account_template_isolation_probe')::text", String.class))
            .isNull();
      }
    }
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isFalse();
  }

  @Test
  void actualTamperedOriginRefusesClosureWithoutNegativeProofOrCandidateMutation()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      var permit = session.beginOriginObservation(CLOCK);
      var reservation =
          session.gs.commitWithReceivingOrigin(session.capacityClient, session.capacityRequest);
      var resolution = session.capacityOwner.resolveOrigin(session.capacityRequest, GS, false);
      byte[] candidate = session.gs.physicalSession();
      session.gs.corruptOriginDigestForFault();
      var physical = session.gs.originPhysicalImage();
      assertThatThrownBy(() -> session.deliverOriginResolution(resolution, permit, CLOCK))
          .isInstanceOf(StatusRuntimeException.class);
      assertThat(session.gs.originPhysicalImage()).isEqualTo(physical);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThatThrownBy(() ->
              session.capacityRead.readExact(
                  session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5)))
          .isInstanceOf(StatusRuntimeException.class);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT status FROM game_session_original_new_capacity_execution")
                  .get("status", String.class))
          .isEqualTo("CLOSURE_CLAIMED");
    }
  }

  @Test
  void prechargeOutsideEvaluationWindowCannotInitializeOriginWithLongerCallerDeadline()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      // Precharge samples a clock before the evaluation's admissible window.
      var clockBeforeEvaluation = Clock.offset(CLOCK, java.time.Duration.ofSeconds(-10));
      long callerDeadline = CLOCK.millis() + 30_000L;
      String accountCapacity = session.capacityImage();
      assertThatThrownBy(() ->
              session.gs.prepareReceivingOrigin(
                  session.capacityRequest, clockBeforeEvaluation, callerDeadline))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW capacity evidence budget is unavailable");
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(org.jooq.impl.DSL.table("game_session_original_new_capacity_origin")))
          .isZero();
      assertThat(session.gs.originMarkerTtl(session.capacityRequest)).isEqualTo(-2L);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(
                      org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
          .isZero();
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
      assertThat(session.capacityImage()).isEqualTo(accountCapacity);
    }
  }

  @Test
  void expiredRedisInitBudgetRetainsOnlyTheUninstalledOrigin() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      // This is the already-supported origin-only manual composition, not precharge. A
      // skewed owner clock passes request binding but produces an already-expired Redis cutoff.
      var clockBehindRedis = Clock.offset(CLOCK, Duration.ofSeconds(-10));
      long callerDeadline = CLOCK.millis() + 30_000L;
      String accountCapacity = session.capacityImage();
      assertThatThrownBy(() ->
              session.gs.prepareReceivingOriginOnly(
                  session.capacityRequest, clockBehindRedis, callerDeadline))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact physical capacity origin custody unavailable");
      var origin =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT state,physical_marker_installed FROM"
                      + " game_session_original_new_capacity_origin WHERE admission_attempt_id=?",
                  session.capacityRequest.admissionAttemptId());
      assertThat(origin.get("state", String.class)).isEqualTo("OPEN");
      assertThat(origin.get("physical_marker_installed", Boolean.class)).isFalse();
      assertThat(session.gs.originMarkerTtl(session.capacityRequest)).isEqualTo(-2L);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(
                      org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
          .isZero();
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
      assertThat(session.capacityImage()).isEqualTo(accountCapacity);
    }
  }

  @Test
  void missingInstalledOriginMarkerRefusesRetryAndTransferWithoutRecreation() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      var reservation = session.capacityOwner.commit(session.capacityRequest, GS);
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);

      String originSql = session.gs.originSqlImage();
      String accountCapacity = session.capacityImage();
      byte[] candidate = session.gs.physicalSession();
      assertThat(session.gs.originPhysicalImage())
          .containsEntry("state", "OPEN")
          .containsEntry("pttl", "-1");
      session.gs.removeOriginMarkerForFault();
      assertThat(session.gs.originPhysicalImage())
          .containsOnlyKeys("pttl")
          .containsEntry("pttl", "-2");

      assertThatThrownBy(() -> session.gs.prepareReceivingOrigin(session.capacityRequest))
          .isInstanceOf(IllegalStateException.class);
      assertThat(session.gs.originPhysicalImage())
          .containsOnlyKeys("pttl")
          .containsEntry("pttl", "-2");
      assertThat(session.gs.originSqlImage()).isEqualTo(originSql);
      assertThat(session.capacityImage()).isEqualTo(accountCapacity);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);

      assertThatThrownBy(() -> session.gs.handoffReceivingOrigin())
          .isInstanceOf(IllegalStateException.class);
      assertThat(session.gs.originPhysicalImage())
          .containsOnlyKeys("pttl")
          .containsEntry("pttl", "-2");
      assertThat(session.gs.originSqlImage()).isEqualTo(originSql);
      assertThat(session.capacityImage()).isEqualTo(accountCapacity);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
    }
  }

  @Test
  void actualOriginCallbackRacesOwnerMovementWithoutLosingDenialOrReplenishingBudget()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var request = session.prepareReceivingOriginWithRetainedQuotaDenial();
      var permit = session.beginOriginObservation(request, CLOCK);
      var denied = session.capacityOwner.resolveOrigin(request, GS, true);
      var start = new java.util.concurrent.CountDownLatch(1);
      try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
        var callback =
            executor.submit(() -> {
              start.await();
              try {
                session.deliverOriginResolution(denied, permit, CLOCK);
                return true;
              } catch (StatusRuntimeException refusal) {
                return false;
              }
            });
        var movement =
            executor.submit(() -> {
              start.await();
              session.gs.handoffReceivingOrigin();
              return true;
            });
        start.countDown();
        assertThat(movement.get(10, TimeUnit.SECONDS)).isTrue();
        boolean received = callback.get(10, TimeUnit.SECONDS);
        var image = session.gs.originBudgetImage();
        assertThat(image.get("recovery_observations")).isEqualTo(1);
        assertThat((Long) image.get("custody_owner_fence")).isGreaterThan(permit.custodyFence());
        if (received) assertThat(image.get("state")).isEqualTo("DENIED");
        var successor = session.beginOriginObservation(request, CLOCK);
        assertThat(successor.ordinal()).isEqualTo(2);
        session.deliverOriginResolution(denied, successor, CLOCK);
        assertThat(session.gs.originPhysicalImage())
            .containsEntry("state", "DENIED")
            .containsEntry("pttl", "-1");
        assertThat(
                session.dsl.fetchCount(
                    org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
            .isZero();
      }
    }
  }

  @Test
  void actualExpiredOriginPolicyRetainsBudgetAndRejectsFurtherObservation() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      var permit = session.beginOriginObservation(CLOCK);
      var image = session.gs.originBudgetImage();
      var expired =
          Clock.fixed(
              ((java.time.OffsetDateTime) image.get("recovery_deadline"))
                  .toInstant()
                  .plusNanos(1000),
              ZoneOffset.UTC);
      assertThatThrownBy(() -> session.beginOriginObservation(expired))
          .isInstanceOf(StatusRuntimeException.class);
      var unknown = session.capacityOwner.resolveOrigin(session.capacityRequest, GS, false);
      assertThatThrownBy(() -> session.deliverOriginResolution(unknown, permit, expired))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(session.gs.originBudgetImage()).isEqualTo(image);
      assertThat(session.gs.originPhysicalImage()).containsEntry("state", "OPEN");
    }
  }

  @Test
  void actualOriginCallbackConstructsDualStoreClosedFromRetainedAccountReservation()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      var permit = session.beginOriginObservation(CLOCK);
      var reservation =
          session.gs.commitWithReceivingOrigin(session.capacityClient, session.capacityRequest);
      var resolution = session.capacityOwner.resolveOrigin(session.capacityRequest, GS, false);
      assertThat(resolution.reservation()).isEqualTo(reservation);
      session.deliverOriginResolution(resolution, permit, CLOCK);
      var budget = session.gs.originBudgetImage();
      assertThat(budget.get("recovery_observations")).isEqualTo(1);
      assertThat(budget.get("reservation_policy_applied")).isEqualTo(true);
      assertThat(((java.time.OffsetDateTime) budget.get("recovery_deadline")).toInstant())
          .isEqualTo(resolution.continuationPolicy().deadline());
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT status FROM game_session_original_new_capacity_execution")
                  .get("status", String.class))
          .isEqualTo("CLOSED");
      var read =
          session.capacityRead.readExact(
              session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5));
      assertThat(read.disposition())
          .isEqualTo(
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .Disposition.NOT_EXECUTED_AFTER_AUTHORIZATION);
      assertThat(session.gs.originPhysicalImage())
          .containsEntry("state", "CLOSURE_CLAIMED")
          .containsEntry("pttl", "-1");
      assertThat(session.gs.finalReadCalls()).isZero();
      var physical = session.gs.originPhysicalImage();
      assertThatThrownBy(() ->
              session.gs.complete(
                  session.client,
                  session.jwks,
                  session.jwt,
                  CLOCK.millis() + 5000,
                  session.capacityClient,
                  session.capacityRequest))
          .isInstanceOf(RuntimeException.class);
      assertThat(session.gs.originPhysicalImage()).isEqualTo(physical);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT status FROM game_session_original_new_capacity_execution")
                  .get("status", String.class))
          .isEqualTo("CLOSED");
    }
  }

  @Test
  void actualUnknownOriginCallbackConsumesDurableBudgetWithoutInventingReservation()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      Clock observationClock = Clock.fixed(CLOCK.instant(), ZoneOffset.UTC);
      var permit = session.beginOriginObservation(observationClock);
      var unknown = session.capacityOwner.resolveOrigin(session.capacityRequest, GS, false);
      assertThat(unknown.status().name()).isEqualTo("UNKNOWN");
      assertThatThrownBy(() -> session.deliverOriginResolution(unknown, permit, observationClock))
          .isInstanceOf(StatusRuntimeException.class);
      assertThat(session.gs.originBudgetImage())
          .containsEntry("recovery_observations", 1)
          .containsEntry("state", "OPEN");
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(
                      org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
          .isZero();
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
      var beforeRetry = session.gs.originBudgetImage();
      assertThatThrownBy(() -> session.beginOriginObservation(observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Origin continuation held");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(beforeRetry);
      var next = session.beginOriginObservation(Clock.fixed(permit.deadline(), ZoneOffset.UTC));
      assertThat(next.ordinal()).isEqualTo(2);
    }
  }

  @Test
  void actualNoAcceptOriginCallbackRetiresOnlyExactCustodyAndExcludesDelayedCommit()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var request = session.prepareReceivingOriginWithRetainedQuotaDenial();
      Clock observationClock = Clock.fixed(CLOCK.instant(), ZoneOffset.UTC);
      var permit = session.beginOriginObservation(request, observationClock);
      var denied = session.capacityOwner.resolveOrigin(request, GS, true);
      assertThat(denied.status().name()).isEqualTo("NO_ACCEPT_RETAINED");
      var beforeOverlap = session.gs.originBudgetImage();
      assertThatThrownBy(() -> session.beginOriginObservation(request, observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Origin continuation held");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(beforeOverlap);
      session.deliverOriginResolution(denied, permit, observationClock);
      assertThat(session.gs.originPhysicalImage())
          .containsEntry("state", "DENIED")
          .containsEntry("pttl", "-1");
      var replay =
          assertThrows(
              AccountTenantCapacityRepository.CapacityException.class,
              () -> session.capacityOwner.commit(request, GS));
      assertThat(replay.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
      assertThat(replay.durableDenialId()).isEqualTo(denied.denialId());
      assertExactAccountDenial(session, request, replay.code(), replay.durableDenialId());
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(
                      org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
          .isZero();
    }
  }

  @Test
  void actualOriginHandoffPreservesBudgetAndRefusesStillLiveOldCustodyCallback() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var request = session.prepareReceivingOriginWithRetainedQuotaDenial();
      Clock observationClock = Clock.fixed(CLOCK.instant(), ZoneOffset.UTC);
      var permit = session.beginOriginObservation(request, observationClock);
      var beforeOverlap = session.gs.originBudgetImage();
      assertThatThrownBy(() -> session.beginOriginObservation(request, observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Origin continuation held");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(beforeOverlap);
      var denied = session.capacityOwner.resolveOrigin(request, GS, true);
      assertThat(denied.status().name()).isEqualTo("NO_ACCEPT_RETAINED");
      var before = session.gs.originBudgetImage();
      session.gs.handoffReceivingOrigin();
      var moved = session.gs.originBudgetImage();
      for (String field :
          List.of(
              "recovery_deadline",
              "recovery_max_observations",
              "recovery_observations",
              "last_observation_deadline",
              "last_observation_custody_fence",
              "reservation_policy_applied"))
        assertThat(moved.get(field)).isEqualTo(before.get(field));
      assertThat((Long) moved.get("custody_owner_fence"))
          .isGreaterThan((Long) before.get("custody_owner_fence"));
      assertThat(observationClock.instant()).isBefore(permit.deadline());
      var physical = session.gs.originPhysicalImage();
      assertThatThrownBy(() -> session.deliverOriginResolution(denied, permit, observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Exact origin custody unavailable");
              });
      var rebound =
          new Permit(
              permit.requestDigest(),
              permit.originDigest(),
              (String) moved.get("custody_owner_id"),
              (Long) moved.get("custody_owner_fence"),
              permit.ordinal(),
              permit.deadline());
      assertThatThrownBy(() -> session.deliverOriginResolution(denied, rebound, observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Exact origin custody unavailable");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(moved);
      assertThat(session.gs.originPhysicalImage()).isEqualTo(physical);
      var successor = session.beginOriginObservation(request, observationClock);
      assertThat(successor.ordinal()).isEqualTo(2);
      assertThat(successor.custodyFence()).isGreaterThan(permit.custodyFence());
      assertThat(session.gs.originBudgetImage())
          .containsEntry("last_observation_custody_fence", successor.custodyFence());
      session.deliverOriginResolution(denied, successor, observationClock);
      assertThat(session.gs.originPhysicalImage()).containsEntry("state", "DENIED");
    }
  }

  @Test
  void actualTransferredOpenOriginClosesTheOriginalRetainedReservation() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var request = session.capacityRequest;
      session.gs.prepareReceivingOrigin(request);
      // GS records that its Account send may have happened before Account commits.
      var reservation = session.gs.commitWithReceivingOrigin(session.capacityClient, request);
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      Clock observationClock = Clock.fixed(CLOCK.instant(), ZoneOffset.UTC);
      var original = session.beginOriginObservation(observationClock);
      var beforeOverlap = session.gs.originBudgetImage();
      assertThatThrownBy(() -> session.beginOriginObservation(observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Origin continuation held");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(beforeOverlap);
      var resolution = session.capacityOwner.resolveOrigin(request, GS, false);
      assertThat(resolution.reservation()).isEqualTo(reservation);
      String accountBefore = session.capacityImage();
      byte[] candidate = session.gs.physicalSession();
      var execution =
          new OriginalNewCapacityExecution(
              request,
              reservation,
              session.gs.decisionId(),
              "sha256:" + OriginalNewCapacityExecution.sha256(candidate),
              original.custodyOwner(),
              original.custodyFence());

      session.gs.handoffReceivingOrigin();
      var moved = session.gs.originBudgetImage();
      assertThat(moved)
          .containsEntry("state", "OPEN")
          .containsEntry("recovery_observations", 1)
          .containsEntry("last_observation_custody_fence", original.custodyFence());
      assertThat(observationClock.instant()).isBefore(original.deadline());
      assertThatThrownBy(
              () -> session.deliverOriginResolution(resolution, original, observationClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Exact origin custody unavailable");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(moved);
      assertThat(session.gs.capacityExecutionPhysicalImage(request.admissionAttemptId()))
          .containsOnlyKeys("pttl")
          .containsEntry("pttl", "-2");

      String transitionBefore = session.gsReceiptImage();
      var successor = session.beginOriginObservation(observationClock);
      assertThat(successor.ordinal()).isEqualTo(2);
      assertThat(successor.custodyFence()).isGreaterThan(original.custodyFence());
      session.deliverOriginResolution(resolution, successor, observationClock);
      assertThat(session.gs.originBudgetImage())
          .containsEntry("state", "CLOSURE_CLAIMED")
          .containsEntry("last_observation_custody_fence", successor.custodyFence());
      assertThat(session.gs.originPhysicalImage())
          .containsEntry("state", "CLOSURE_CLAIMED")
          .containsEntry("owner", successor.custodyOwner())
          .containsEntry("fence", Long.toString(successor.custodyFence()))
          .containsEntry("pttl", "-1");

      var closed =
          session
              .gs
              .dsl()
              .fetchSingle("SELECT * FROM game_session_original_new_capacity_execution");
      assertThat(closed.get("status", String.class)).isEqualTo("CLOSED");
      assertThat(closed.get("selected_owner_id", String.class)).isEqualTo(original.custodyOwner());
      assertThat(closed.get("selected_owner_fence", Long.class)).isEqualTo(original.custodyFence());
      assertThat(closed.get("execution_digest", String.class)).isEqualTo(execution.digest());
      assertThat(closed.get("canonical_execution", byte[].class))
          .containsExactly(execution.canonicalBytes());
      assertThat(closed.get("terminal_readback", byte[].class)).isNotEmpty();
      assertThat(session.gs.capacityExecutionPhysicalImage(request.admissionAttemptId()))
          .isEqualTo(
              Map.of(
                  "state",
                  "CLOSED",
                  "digest",
                  execution.digest(),
                  "binding",
                  new String(execution.canonicalBytes(), StandardCharsets.UTF_8),
                  "pttl",
                  "-1"));

      var read =
          session.capacityRead.readExact(request, reservation, CLOCK.instant().plusSeconds(5));
      assertThat(read.disposition())
          .isEqualTo(
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .Disposition.NOT_EXECUTED_AFTER_AUTHORIZATION);
      assertThat(read.authenticatedOwnerWorkload()).isEqualTo(GS);
      assertThat(read.reservation()).isEqualTo(reservation);
      assertThat(read.currentOwnerFence()).isEqualTo(successor.custodyFence());
      assertThat(read.authoritativeStateDigest()).isEqualTo(execution.candidateDigest());
      var usage =
          session.dsl.fetchSingle(
              "SELECT held_units,used_units FROM account_tenant_capacity_usage WHERE tenant_uuid=?"
                  + " AND owner_service='game-session-service'",
              request.identity().tenantId());
      assertThat(usage.get("held_units", Long.class)).isOne();
      assertThat(usage.get("used_units", Long.class)).isZero();
      assertThat(session.capacityImage()).isEqualTo(accountBefore);
      assertThat(session.gsReceiptImage()).isEqualTo(transitionBefore);
      assertProvisionalUnchanged(session, candidate);
      assertThat(session.gs.finalReadCalls()).isZero();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void originOnlyHandoffRecoversWithTheSameLivePrivateGrant(boolean failCapture) throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOriginOnly(session.capacityRequest);
      var before = session.gs.originBudgetImage();
      if (failCapture) {
        session.gs.handoffReceivingOriginAfterFailedCapture();
      } else {
        session.gs.handoffReceivingOriginAfterLostConfirmation();
      }
      var after = session.gs.originBudgetImage();
      assertThat((Long) after.get("custody_owner_fence"))
          .isGreaterThan((Long) before.get("custody_owner_fence"));
      assertThat(after.get("recovery_observations")).isEqualTo(before.get("recovery_observations"));
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchCount(
                      org.jooq.impl.DSL.table("game_session_original_new_capacity_execution")))
          .isZero();
    }
  }

  @Test
  void completedOriginHandoffRecoversAfterTheSuccessorClaimsAnOpenOrigin() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var request = session.prepareReceivingOriginWithRetainedQuotaDenial();
      var denied = session.capacityOwner.resolveOrigin(request, GS, true);
      session.gs.handoffReceivingOriginAfterLostConfirmation(() -> {
        var permit = session.beginOriginObservation(request, CLOCK);
        session.deliverOriginResolution(denied, permit, CLOCK);
        assertThat(session.gs.originPhysicalImage()).containsEntry("state", "DENIED");
        return null;
      });
      assertThat(session.gs.originBudgetImage()).containsEntry("state", "DENIED");
      assertThat(session.gs.originPhysicalImage()).containsEntry("state", "DENIED");
    }
  }

  @Test
  void actualOriginObservationExhaustionRetainsHoldAndCannotResetOnRecreatedReceiver()
      throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      session.gs.prepareReceivingOrigin(session.capacityRequest);
      Clock observationClock = Clock.fixed(CLOCK.instant(), ZoneOffset.UTC);
      for (int ordinal = 1; ordinal <= 12; ordinal++) {
        var permit = session.beginOriginObservation(observationClock, Duration.ofSeconds(2));
        assertThat(permit.ordinal()).isEqualTo(ordinal);
        observationClock = Clock.fixed(permit.deadline(), ZoneOffset.UTC);
      }
      var before = session.gs.originBudgetImage();
      Clock exhaustedClock = observationClock;
      assertThat(exhaustedClock.instant())
          .isBefore(((java.time.OffsetDateTime) before.get("recovery_deadline")).toInstant());
      assertThatThrownBy(() -> session.beginOriginObservation(exhaustedClock))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Origin continuation held");
              });
      assertThat(session.gs.originBudgetImage()).isEqualTo(before).containsEntry("state", "OPEN");
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
    }
  }

  @Test
  void actualCoordinatorConfirmsAndRecreatedOwnersRetryExactOriginalResult() throws Exception {
    try (Session session = session();
        OriginalNewCredential before = session.issue()) {
      byte[] handle = before.opaqueRebindHandle();
      try {
        var first = session.complete();
        Genesis confirmed = session.genesis();
        assertConfirmed(first, confirmed);
        assertThat(session.gs.finalReadCalls()).isOne();
        ActiveRegistryReadback active =
            session.registry.requireExactOriginalNewActiveRecord(confirmed);
        byte[] sessionBytes = session.gs.physicalSession();
        assertPhysicalSession(sessionBytes, first);
        String rows = session.durableImage();
        String capacity = session.capacityImage();
        String decisions = session.capacityDecisionImage();
        var reservation =
            session.dsl.fetchSingle(
                "SELECT reservation_id, reservation_fence, state"
                    + " FROM account_tenant_capacity_reservations"
                    + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
                session.capacityRequest.identity().tenantId(),
                session.capacityRequest.identity().requestId(),
                session.capacityRequest.identity().admissionId());
        assertThat(reservation.get("state", String.class)).isEqualTo("RESERVED");
        int commitsBefore = session.capacityCommitRpcCalls.get();
        int outcomeReadsBefore = session.capacityOutcomeRpcCalls.get();
        int reservationReadsBefore = session.capacityReservationRpcCalls.get();
        var retained =
            session.capacityClient.commitWithOwnedSendBoundary(
                session.capacityRequest,
                CLOCK.millis() + 5_000L,
                (wall, monotonic) ->
                    new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.READ_RETAINED,
                        sent -> {
                          throw new AssertionError("Retained read must not finish a creating send");
                        }));
        assertThat(session.capacityCommitRpcCalls).hasValue(commitsBefore);
        assertThat(session.capacityOutcomeRpcCalls).hasValue(outcomeReadsBefore);
        assertThat(session.capacityReservationRpcCalls).hasValue(reservationReadsBefore + 1);
        assertThat(retained.identity()).isEqualTo(session.capacityRequest.identity());
        assertThat(retained.admissionAttemptId())
            .isEqualTo(session.capacityRequest.admissionAttemptId());
        assertThat(retained.mutationDigest()).isEqualTo(session.capacityRequest.mutationDigest());
        assertThat(retained.reservationId())
            .isEqualTo(reservation.get("reservation_id", UUID.class));
        assertThat(retained.reservationFence())
            .isEqualTo(reservation.get("reservation_fence", Long.class));
        assertThat(retained.state())
            .isEqualTo(
                TenantCapacityAdmission.State.valueOf(reservation.get("state", String.class)));
        assertThat(session.durableImage()).isEqualTo(rows);
        assertThat(session.capacityImage()).isEqualTo(capacity);
        assertThat(session.capacityDecisionImage()).isEqualTo(decisions);
        var physical = new java.util.TreeMap<>(session.gs.capacityStateImage());
        var physicalLeases = session.gs.capacityLeaseOwnerImage();
        var physicalWithoutLeaseValues = withoutLeaseValues(physical);
        var regionFences = regionFenceImage(session);
        session.stopCapacityServer();
        session.restartAccount();
        int confirmationsBefore = session.confirmations.size();
        var retry = session.complete();
        assertThat(retry).isEqualTo(first);
        // Replay requalifies against the exact retained attempt and reservation at Account.
        var replayed =
            session.confirmations.subList(confirmationsBefore, session.confirmations.size());
        assertThat(replayed).isNotEmpty();
        var selector =
            net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec
                .parseConfirmOriginalNewGameplayAdmissionRequest(replayed.get(replayed.size() - 1))
                .committedCapacityRequest();
        assertThat(selector).isNotNull();
        var retainedExecution =
            session
                .gs
                .dsl()
                .fetchSingle(
                    "SELECT admission_attempt_id, reservation_id, reservation_fence"
                        + " FROM game_session_original_new_capacity_execution");
        assertThat(selector.attempt().admissionAttemptId())
            .isEqualTo(retainedExecution.get("admission_attempt_id", UUID.class));
        assertThat(selector.reservationId())
            .isEqualTo(retainedExecution.get("reservation_id", UUID.class));
        assertThat(selector.reservationFence())
            .isEqualTo(retainedExecution.get("reservation_fence", Long.class));
        assertThat(MessageDigest.isEqual(session.gs.physicalSession(), sessionBytes)).isTrue();
        assertThat(session.durableImage()).isEqualTo(rows);
        assertThat(session.capacityImage()).isEqualTo(capacity);
        assertThat(session.capacityDecisionImage()).isEqualTo(decisions);
        var replayedPhysical = new java.util.TreeMap<>(session.gs.capacityStateImage());
        assertThat(withoutLeaseValues(replayedPhysical)).isEqualTo(physicalWithoutLeaseValues);
        assertThat(session.gs.capacityLeaseOwnerImage()).isEqualTo(physicalLeases);
        assertThat(regionFenceImage(session)).isEqualTo(regionFences);
        try (OriginalNewCredential replay = session.issue()) {
          assertSameCredential(before, replay, handle);
        }
        assertSameRegistry(
            active, session.registry.requireExactOriginalNewActiveRecord(session.genesis()));
        assertThat(session.gs.finalReadCalls()).isOne();
      } finally {
        Arrays.fill(handle, (byte) 0);
      }
    }
  }

  @Test
  void revokedLineageIsRefusedWhileRetainedGameSessionBytesStayUnchanged() throws Exception {
    try (Session session = session();
        OriginalNewCredential issued = session.issue()) {
      // Issued but not yet confirmed: there is no admitted lineage to report ACTIVE.
      assertLineageRefused(
          session.client, lineage(session.genesis()), Status.Code.FAILED_PRECONDITION);
      assertChecked(session, lineage(session.genesis()), false);

      assertConfirmed(session.complete(), session.genesis());
      OriginalNewLineage lineage = session.gs.lastLineage();
      assertThat(lineage).isEqualTo(lineage(session.genesis()));
      assertThat(lineage.lineageId()).isEqualTo(issued.lineageId());
      byte[] retained = session.gs.physicalSession();
      String durable = session.durableImage();
      session.client.requireActiveOriginalNewLineage(lineage);
      session.client.requireActiveOriginalNewLineage(lineage);
      assertChecked(session, lineage, true);
      assertThat(session.durableImage()).isEqualTo(durable);

      UUID id = lineage.lineageId();
      UUID lease = lineage.originalLeaseId();
      long leaseFence = lineage.originalLeaseFence();
      String leaseSha = lineage.originalLeaseSha256();
      String token = lineage.tokenSha256();
      long generation = lineage.tokenGeneration();
      long fence = lineage.issuanceFence();
      String other = "0".repeat(64);
      UUID random = UUID.randomUUID();
      for (OriginalNewLineage wrong :
          List.of(
              new OriginalNewLineage(random, lease, leaseFence, leaseSha, token, generation, fence),
              new OriginalNewLineage(id, random, leaseFence, leaseSha, token, generation, fence),
              new OriginalNewLineage(id, lease, leaseFence + 1, leaseSha, token, generation, fence),
              new OriginalNewLineage(id, lease, leaseFence, other, token, generation, fence),
              new OriginalNewLineage(id, lease, leaseFence, leaseSha, other, generation, fence),
              new OriginalNewLineage(id, lease, leaseFence, leaseSha, token, generation + 1, fence),
              new OriginalNewLineage(
                  id, lease, leaseFence, leaseSha, token, generation, fence + 1))) {
        assertLineageRefused(session.client, wrong, Status.Code.FAILED_PRECONDITION);
        assertChecked(session, wrong, false);
      }
      try (var wrongPeer = session.leaseClient("account-client")) {
        assertLineageRefused(wrongPeer, lineage, Status.Code.PERMISSION_DENIED);
      }
      assertThat(session.durableImage()).isEqualTo(durable);

      session.revokeLineage();
      assertLineageRefused(session.client, lineage, Status.Code.FAILED_PRECONDITION);
      assertChecked(session, lineage, false);
      // Game Session's own state cannot show the revocation: its session bytes are unchanged.
      assertThat(MessageDigest.isEqual(session.gs.physicalSession(), retained)).isTrue();
    }
  }

  @Test
  void advancedAccountAuthorityRefusesTheConfirmedLineage() throws Exception {
    canonicalRoleBirth = true;
    try (Session session = session()) {
      assertConfirmed(session.complete(), session.genesis());
      OriginalNewLineage lineage = session.gs.lastLineage();
      session.client.requireActiveOriginalNewLineage(lineage);
      byte[] retained = session.gs.physicalSession();
      AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest.advanceAccountAuthority(
          session.account);
      // The exact read may not be able to tell; the generation that moved can.
      assertChecked(session, lineage, false);
      assertThatThrownBy(() -> session.client.requireActiveOriginalNewLineage(lineage))
          .isInstanceOf(IllegalStateException.class)
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getCode())
                  .isIn(Status.Code.FAILED_PRECONDITION, Status.Code.UNAVAILABLE));
      assertThat(MessageDigest.isEqual(session.gs.physicalSession(), retained)).isTrue();
    }
  }

  @Test
  void missingRegistryRecordLeavesTheLineageUnknownAndRefused() throws Exception {
    try (Session session = session()) {
      assertConfirmed(session.complete(), session.genesis());
      OriginalNewLineage lineage = session.gs.lastLineage();
      session.client.requireActiveOriginalNewLineage(lineage);
      session.redis.dropRegistryRecord(lineage.tokenSha256());
      assertLineageRefused(session.client, lineage, Status.Code.UNAVAILABLE);
    }
  }

  @Test
  void theLineageOutlivesItsTokenAndTheResumeWindowButNoRevocation() throws Exception {
    try (Session session = session()) {
      session.gs.useLongestSession();
      session.complete();
      OriginalNewLineage lineage = session.gs.lastLineage();
      Genesis genesis = session.genesis();
      Instant tokenExpiry = Instant.ofEpochSecond(genesis.expiresAtEpochSecond());
      assertThat(tokenExpiry.toEpochMilli())
          .isLessThan(genesis.confirmedContinuityExpiresAtMillis());

      session.restartAccount(Clock.fixed(tokenExpiry.minusSeconds(1), ZoneOffset.UTC));
      session.client.requireActiveOriginalNewLineage(lineage);
      assertChecked(session, lineage, true);
      // From here the token is dead, so neither its registry entry nor the window matters.
      session.restartAccount(
          Clock.fixed(
              Instant.ofEpochMilli(genesis.confirmedContinuityExpiresAtMillis())
                  .plus(Duration.ofHours(3)),
              ZoneOffset.UTC));
      session.client.requireActiveOriginalNewLineage(lineage);
      assertChecked(session, lineage, true);
      session.redis.dropRegistryRecord(lineage.tokenSha256());
      session.client.requireActiveOriginalNewLineage(lineage);
      session.revokeLineage();
      assertLineageRefused(session.client, lineage, Status.Code.FAILED_PRECONDITION);
      assertChecked(session, lineage, false);
    }
  }

  @Test
  void lineageReadStopsWaitingForTheAccountLockWithItsCaller() throws Exception {
    try (Session session = session()) {
      assertConfirmed(session.complete(), session.genesis());
      OriginalNewLineage lineage = session.gs.lastLineage();
      // Warm the same receiver/client before starting the bounded lock-wait observation.
      session.client.requireActiveOriginalNewLineage(lineage);
      try (var inspector = session.account.dataSource.getConnection();
          var holder = session.account.dataSource.getConnection();
          var caller = Executors.newVirtualThreadPerTaskExecutor()) {
        holder.setAutoCommit(false);
        var locked = DSL.using(holder, SQLDialect.POSTGRES);
        locked.fetch("SELECT account_uuid FROM accounts FOR UPDATE");
        // The batched check takes no lock, so a busy account never holds up the others.
        assertChecked(session, lineage, true);
        int blocker = locked.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
        var read =
            caller.submit(() ->
                catchThrowable(() -> session.client.requireActiveOriginalNewLineage(lineage)));
        org.awaitility.Awaitility.await()
            .pollDelay(Duration.ZERO)
            .pollInterval(Duration.ofMillis(10))
            .atMost(Duration.ofSeconds(2))
            .untilAsserted(() -> {
              assertThat(
                      DSL.using(inspector, SQLDialect.POSTGRES)
                          .fetchSingle(
                              "SELECT count(*) FROM pg_stat_activity"
                                  + " WHERE ? = ANY(pg_blocking_pids(pid))"
                                  + " AND query LIKE 'SELECT account_uuid FROM accounts"
                                  + " WHERE account_uuid = % FOR UPDATE'",
                              blocker)
                          .get(0, Long.class))
                  .isEqualTo(1L);
              assertThat(read.isDone()).isFalse();
            });
        assertThat(read.get(3, TimeUnit.SECONDS))
            .isInstanceOf(IllegalStateException.class)
            .satisfies(failure ->
                assertThat(Status.fromThrowable(failure).getCode())
                    .isIn(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED));
        // The lock is still held, so only the read's own limit can have ended its wait.
        org.awaitility.Awaitility.await()
            .atMost(Duration.ofSeconds(2))
            .untilAsserted(() ->
                assertThat(
                        DSL.using(inspector, SQLDialect.POSTGRES)
                            .fetchSingle(
                                "SELECT count(*) FROM pg_stat_activity"
                                    + " WHERE ? = ANY(pg_blocking_pids(pid))",
                                blocker)
                            .get(0, Long.class))
                    .isZero());
        holder.rollback();
      }
      session.client.requireActiveOriginalNewLineage(lineage);
    }
  }

  @Test
  void lineageCheckLeavesOutWhatNeitherReadCanDecide() throws Exception {
    try (Session session = session()) {
      assertConfirmed(session.complete(), session.genesis());
      OriginalNewLineage lineage = session.gs.lastLineage();
      // A position with no event behind it: neither ACTIVE nor ENDED is proven.
      moveMembershipPosition(session, 1L);
      assertThat(session.client.checkOriginalNewLineages(List.of(lineage)))
          .isEqualTo(new LineageCheck(Set.of(), Set.of()));
      moveMembershipPosition(session, -1L);
      assertChecked(session, lineage, true);
    }
  }

  /** Account's own guards refuse this, so they are off for this one write. */
  private static void moveMembershipPosition(Session session, long by) throws SQLException {
    try (var connection = session.account.dataSource.getConnection()) {
      var sql = DSL.using(connection, SQLDialect.POSTGRES);
      sql.execute("SET session_replication_role = replica");
      assertThat(
              sql.execute(
                  "UPDATE account_authority_outbox_streams SET last_sequence = last_sequence + ?"
                      + " WHERE outbox_stream_key LIKE '%:membership/%'",
                  by))
          .isPositive();
      sql.execute("SET session_replication_role = DEFAULT");
    }
  }

  private static void assertChecked(Session session, OriginalNewLineage lineage, boolean active) {
    var check = session.client.checkOriginalNewLineages(List.of(lineage));
    assertThat(check.active().contains(lineage)).isEqualTo(active);
    assertThat(check.ended().contains(lineage)).isEqualTo(!active);
  }

  private static OriginalNewLineage lineage(Genesis genesis) {
    return new OriginalNewLineage(
        genesis.lineageId(),
        genesis.leaseId(),
        genesis.leaseFence(),
        genesis.originalLeaseEvidenceSha256(),
        genesis.tokenHash(),
        genesis.tokenGeneration(),
        genesis.issuanceFence());
  }

  private static void assertLineageRefused(
      AccountGameplayAdmissionLeaseClient client, OriginalNewLineage lineage, Status.Code code) {
    assertThatThrownBy(() -> client.requireActiveOriginalNewLineage(lineage))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(failure -> assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(code));
  }

  @Test
  void receivingOriginReplaysCommittedFinalWithoutAnotherDispatch() throws Exception {
    try (Session session = session()) {
      session.enableOriginReceiving();
      var first = session.complete();
      assertConfirmed(first, session.genesis());
      var custody = session.gs.originPhysicalImage();
      assertThat(custody).containsEntry("state", "DISPATCH_CLAIMED");
      var budget = session.gs.originBudgetImage();
      String accountCapacity = session.capacityImage();
      String durable = session.durableImage();
      byte[] physical = session.gs.physicalSession();
      session.restartAccount();
      int commitsBeforeReplay = session.capacityCommitRpcCalls.get();
      assertThat(session.complete()).isEqualTo(first);
      assertThat(session.capacityCommitRpcCalls).hasValue(commitsBeforeReplay);
      int confirmedReads = session.gs.finalReadCalls();
      session.gs.useOrdinaryFinalAdmission();
      assertThatThrownBy(session::complete)
          .isInstanceOf(IllegalStateException.class)
          .hasRootCauseMessage("Exact capacity origin custody unavailable");
      assertThat(session.gs.finalReadCalls()).isEqualTo(confirmedReads);
      assertThat(session.gs.originPhysicalImage()).isEqualTo(custody);
      assertThat(session.gs.originBudgetImage()).isEqualTo(budget);
      assertThat(session.capacityImage()).isEqualTo(accountCapacity);
      assertThat(session.durableImage()).isEqualTo(durable);
      assertThat(session.gs.physicalSession()).containsExactly(physical);
    }
  }

  @Test
  void actualCapacityCommitAndAuthenticatedFinalReadFinalizeExactlyOneHold() throws Exception {
    try (Session session = session()) {
      var first = session.complete();
      var recovery =
          new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
              session.capacityOwner, session.dsl, session.capacityRead, CLOCK);
      var result =
          recovery.reconcile(
              session.capacityRequest,
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .NoCommitAction.RELEASE);
      assertThat(result.state())
          .isEqualTo(
              net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                  .FINALIZED);
      assertThat(
              recovery.reconcile(
                  session.capacityRequest,
                  net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                      .NoCommitAction.RELEASE))
          .isEqualTo(result);
      assertThat(session.complete()).isEqualTo(first);
      var usage =
          session.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid ="
                  + " ? AND owner_service = 'game-session-service'",
              result.identity().tenantId());
      assertThat(usage.get("held_units", Long.class)).isZero();
      assertThat(usage.get("used_units", Long.class)).isOne();
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isOne();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void returningPlayUsesTheGrantTheSchedulerAlreadyAcquiredAfterRestart(
      boolean playBeforeSettlement) throws Exception {
    try (Session session = playableDevSession()) {
      var first = session.complete();
      session.restartCapacityServerWithRetirement();
      session.gs.teardown(session.accountRetirement(), CLOCK, true).end(first.transitionId());
      assertThat(session.gs.servingIndexImage()).isEmpty();

      session.gs.withSchedulerFirstAfterRestart(
          () -> {
            var transitions = org.jooq.impl.DSL.table("game_session_canonical_binding_transition");
            int prior = session.gs.dsl().fetchCount(transitions);
            assertThatThrownBy(() -> session.gs.awaitRestart(100))
                .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
            assertThat(session.gs.dsl().fetchCount(transitions)).isEqualTo(prior);
            if (!playBeforeSettlement) return null;
            // Also lose readiness after a candidate has already been installed. Its obligations
            // must be settled before the next PLAY can take this character.
            var refused = session.gs.prepareReturningAdmission("before-settlement");
            var pending =
                session
                    .client
                    .acquire(
                        refused.requestId(),
                        session.jwt,
                        refused.candidate(),
                        session.gs.target(),
                        refused.generation())
                    .originalLeaseEvidence();
            assertThatThrownBy(() -> refused.install(pending))
                .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
            assertThatThrownBy(() -> session.gs.prepareReturningAdmission("still-fenced"))
                .isInstanceOf(RuntimeException.class);
            session.awaitLeaseExpiry(pending);
            session.awaitPreparationExpiry(refused.decisionId());
            var cleanup = session.gs.expiredSettlement(session.client);
            cleanup.settleExpired(refused.candidate());
            assertThat(cleanup.excludesAdmission(refused.decisionId())).isTrue();
            assertThat(session.leaseState(refused.requestId())).isEqualTo("ABORTED");
            assertThat(session.gs.servingIndexImage()).isEmpty();
            return null;
          },
          () -> {
            session.gs.awaitRestart(2_000);
            var next = session.gs.prepareReturningAdmission("after-restart");
            assertThat(next.candidate().characterId())
                .isEqualTo(session.gs.candidate().characterId());
            assertThat(next.candidate().sessionId())
                .isNotEqualTo(session.gs.candidate().sessionId());
            var returned =
                completeSecond(session, next, session.prepareSecondCapacityRequest(next));
            assertPhysicalSession(next.physicalSession(), returned);
            return null;
          });
    }
  }

  // Advance only the retry schedule. The lease, serving clocks and owner evidence do not change.
  private void dueAgain(Session session, UUID transition, String duty) {
    assertThat(
            session
                .gs
                .dsl()
                .execute(
                    "UPDATE game_session_admitted_teardown_retry SET next_try_at=LEAST(next_try_at,"
                        + " statement_timestamp()) WHERE transition_id=? AND duty=?",
                    transition,
                    duty))
        .isOne();
  }

  private void assertNoRetry(Session session, UUID transition) {
    assertThat(
            session
                .gs
                .dsl()
                .fetchOne(
                    "SELECT 1 FROM game_session_admitted_teardown_retry WHERE transition_id=?",
                    transition))
        .isNull();
  }

  @Test
  void restrictedCompletionWritersSettleOnlyTheirOwnRetry() throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      UUID id = session.complete().transitionId();
      session
          .gs
          .teardown(
              receipt -> {
                throw new IllegalStateException("Hold the terminal receipt for delivery");
              },
              CLOCK,
              true)
          .end(id);
      assertThat(session.teardownState(id)).isEqualTo("TERMINAL");
      session
          .gs
          .dsl()
          .connection(connection -> {
            connection.setAutoCommit(false);
            try {
              var sql = DSL.using(connection, SQLDialect.POSTGRES);
              var schema =
                  DSL.name(sql.fetchSingle("SELECT current_schema()").get(0, String.class));
              var admission = DSL.name("final_admission_" + UUID.randomUUID());
              var delivery = DSL.name("receipt_delivery_" + UUID.randomUUID());
              for (var role : List.of(admission, delivery)) {
                sql.execute("CREATE ROLE {0} NOLOGIN", role);
                sql.execute("GRANT USAGE ON SCHEMA {0} TO {1}", schema, role);
              }
              // Relevant grants from kind_installed_final_admission_storage.py, including
              // ENDED_ATTEMPT_SELECT. The installed PLAY role cannot retire a receipt.
              sql.execute(
                  """
                  GRANT SELECT ON game_session_original_new_capacity_execution,
                    game_session_canonical_binding_transition,
                    game_session_canonical_gameplay_binding_inventory TO {0}
                  """,
                  admission);
              sql.execute(
                  "GRANT UPDATE(status,terminal_readback) ON game_session_original_new_capacity_execution TO {0}",
                  admission);
              sql.execute(
                  "GRANT UPDATE(inventory_revision,lifecycle,issuer_index_state) ON game_session_canonical_gameplay_binding_inventory TO {0}",
                  admission);
              sql.execute(
                  "GRANT SELECT(logout_id,transition_id) ON game_session_original_new_admitted_logout_intent TO {0}",
                  admission);
              sql.execute(
                  "GRANT SELECT(logout_id,transition_id,state) ON game_session_original_new_admitted_teardown TO {0}",
                  admission);
              sql.execute(
                  "GRANT SELECT(transition_id,settlement_id,account_settled_at) ON game_session_expired_admission_settlement TO {0}",
                  admission);
              // The separate teardown writer checks the V1091 terminal evidence and
              // acknowledges the receipt. It has no access to the retry table either.
              sql.execute(
                  """
                  GRANT SELECT ON game_session_canonical_binding_transition,
                    game_session_canonical_issuer_partition_reservation,
                    game_session_canonical_issuer_binding_local_retirement TO {0}
                  """,
                  delivery);
              sql.execute(
                  "GRANT SELECT(logout_id,state), UPDATE(state) ON game_session_original_new_admitted_teardown TO {0}",
                  delivery);

              // Rewind just the two completed transitions under fixture ownership. All actual
              // transitions below run with the migrated guards and triggers enabled.
              var readback =
                  sql.fetchSingle(
                          "SELECT terminal_readback FROM game_session_original_new_capacity_execution WHERE transition_id=?",
                          id)
                      .get(0, byte[].class);
              sql.execute("SET LOCAL session_replication_role = replica");
              sql.execute(
                  "UPDATE game_session_original_new_capacity_execution SET status='AUTHORIZED',terminal_readback=NULL WHERE transition_id=?",
                  id);
              sql.execute(
                  "UPDATE game_session_canonical_gameplay_binding_inventory SET lifecycle='TERMINAL_UNRESOLVED' WHERE transition_id=?",
                  id);
              sql.execute(
                  "DELETE FROM game_session_admitted_teardown_retry WHERE transition_id=?", id);
              sql.execute("SET LOCAL session_replication_role = origin");
              String commit =
                  "UPDATE game_session_original_new_capacity_execution SET status='COMMITTED',terminal_readback=? WHERE transition_id=?";
              var before = connection.setSavepoint();
              sql.execute("SET LOCAL ROLE {0}", admission);
              assertNoDirectRetryAccess(sql);
              assertThat(sql.execute(commit, readback, id)).isOne();
              connection.rollback(before);

              sql.execute(
                  """
                  INSERT INTO game_session_admitted_teardown_retry(transition_id,duty,attempts,next_try_at)
                  SELECT ?,duty,1,now() FROM unnest(ARRAY['FINAL','RELEASE','RECEIPT']) duty
                  """,
                  id);
              sql.execute("SET LOCAL ROLE {0}", admission);
              assertThat(sql.execute(commit, readback, id)).isOne();
              sql.execute("RESET ROLE");
              String pending =
                  "SELECT duty FROM game_session_admitted_teardown_retry WHERE transition_id=?";
              assertThat(sql.fetch(pending, id).getValues(0, String.class))
                  .containsExactlyInAnyOrder("RELEASE", "RECEIPT");
              sql.execute("SET LOCAL ROLE {0}", admission);
              assertThat(
                      sql.execute(
                          "UPDATE game_session_canonical_gameplay_binding_inventory SET lifecycle='TERMINAL' WHERE transition_id=?",
                          id))
                  .isOne();
              sql.execute("RESET ROLE");
              assertThat(sql.fetch(pending, id).getValues(0, String.class))
                  .containsExactly("RECEIPT");
              var logout =
                  sql.fetchSingle(
                          "SELECT logout_id FROM game_session_original_new_admitted_teardown WHERE transition_id=?",
                          id)
                      .get(0, UUID.class);
              sql.execute("SET LOCAL ROLE {0}", delivery);
              assertNoDirectRetryAccess(sql);
              assertThat(
                      sql.execute(
                          "UPDATE game_session_original_new_admitted_teardown SET state='RETIRED' WHERE logout_id=? AND state='TERMINAL'",
                          logout))
                  .isOne();
              sql.execute("RESET ROLE");
              assertThat(sql.fetch(pending, id)).isEmpty();
            } finally {
              connection.rollback();
              connection.setAutoCommit(true);
            }
          });
    }
  }

  private static void assertNoDirectRetryAccess(DSLContext sql) {
    assertThat(
            sql.fetchSingle(
                    """
                    SELECT has_any_column_privilege('game_session_admitted_teardown_retry','SELECT'),
                           has_table_privilege('game_session_admitted_teardown_retry','DELETE'),
                           has_function_privilege('gs_finish_admitted_retry()','EXECUTE')
                    """)
                .intoArray())
        .containsExactly(false, false, false);
  }

  @Test
  void lostLogoutCallerWithFiveThousandOutstandingFinals() throws Exception {
    for (boolean bounded : List.of(false, true)) {
      try (Session session = new Session(CLOCK, 2, 4, true)) {
        var admission = session.complete();
        long elapsed = session.gs.timeRecoveredLogout(bounded);
        assertThat(session.teardownState(admission.transitionId())).isEqualTo("TERMINAL");
        assertThat(session.gs.servingIndexImage()).isEmpty();
        assertThat(session.gs.prepareReturningAdmission("after-recovery").generation())
            .isGreaterThan(session.gs.generation());
        System.out.printf(
            "Recovered logout intent, 5000 outstanding FINALs (controlled lookup only), %s %.2f"
                + " ms%n",
            bounded ? "bounded" : "baseline", elapsed / 1e6);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void expiryWaitsForTheSealedRegionalMoveBeforeReleasingCapacity(boolean disconnect)
      throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      var admission = session.complete();
      var id = admission.transitionId();
      var finish = session.gs.sealBeforeExpiry(disconnect);
      session.restartCapacityServerWithRetirement();
      var later = Clock.offset(CLOCK, Duration.ofHours(1));
      var expiry = session.gs.teardown(session.accountRetirement(), later, true);
      assertThat(expiry.resumeUnfinished()).isOne();
      assertThat(expiry.resumeReceiptDelivery()).isZero();
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchOne(
                      "SELECT state FROM game_session_original_new_admitted_teardown WHERE"
                          + " transition_id=?",
                      id))
          .isNull();
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("before-drain"))
          .isInstanceOf(RuntimeException.class);

      finish.run();
      dueAgain(session, id, "RELEASE");
      assertThat(expiry.resumeUnfinished()).isZero();
      assertThat(session.teardownState(id)).isEqualTo("TERMINAL");
      assertThat(expiry.resumeReceiptDelivery()).isZero();
      assertThat(session.teardownState(id)).isEqualTo("RETIRED");
      assertThat(session.capacityUnits()).containsExactly(0L, 0L);
      assertNoRetry(session, id);
    }
  }

  @Test
  void endedAdmissionLetsTheSameCharacterPlayAgainAndRetiresItsCapacityOnce() throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      var first = session.complete();
      byte[] served = session.gs.physicalSession();
      assertPhysicalSession(served, first);
      // Today's fence: the admitted binding occupies the character until it is ended.
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("too-early"))
          .isInstanceOf(RuntimeException.class);
      var receipts =
          new java.util.concurrent.CopyOnWriteArrayList<
              net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt>();
      net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownOwner
              .ReceiptDelivery
          unreachable =
              receipt -> {
                receipts.add(receipt);
                throw new IllegalStateException("Controlled Account outage");
              };

      // One process stops after closing the session and before any index or receipt is settled.
      assertThatThrownBy(
              () -> session.gs.teardown(unreachable, CLOCK, false).end(first.transitionId()))
          .hasMessage("Redis script is not registered");
      assertThat(session.teardownState(first.transitionId())).isEqualTo("SETTLING");
      assertThat(session.gs.isRegionTopologyReadable(first.transitionId())).isTrue();
      assertThat(receipts).isEmpty();
      assertThat(session.gs.physicalSession()).isNotNull().isNotEqualTo(served);
      assertThatThrownBy(session::complete).isInstanceOf(RuntimeException.class);
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("still-closing"))
          .isInstanceOf(RuntimeException.class);

      // Another process resumes it. The character is free although Account cannot answer yet.
      assertThat(session.gs.servingIndexImage()).hasSize(2);
      var resumed = session.gs.teardown(unreachable, CLOCK, true);
      assertThat(resumed.end(first.transitionId()))
          .isEqualTo(
              net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown.Outcome.ENDED);
      assertThat(session.teardownState(first.transitionId())).isEqualTo("TERMINAL");
      // Players still in the region can be handed over while this ended admission is retained.
      assertThat(session.gs.isRegionTopologyReadable(first.transitionId())).isTrue();
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(resumed.resumeUnfinished()).isZero();
      assertThat(resumed.resumeReceiptDelivery()).isZero();
      assertThat(receipts).hasSize(1);
      dueAgain(session, first.transitionId(), "RECEIPT");
      assertThat(resumed.resumeReceiptDelivery()).isOne();
      assertThat(receipts).hasSize(2);
      assertThat(receipts.get(1)).isEqualTo(receipts.get(0));
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);

      var second = session.gs.prepareReturningAdmission("returning");
      assertThat(second.candidate().characterId()).isEqualTo(session.gs.candidate().characterId());
      assertThat(second.candidate().sessionId()).isNotEqualTo(session.gs.candidate().sessionId());
      var secondRequest = session.prepareSecondCapacityRequest(second);
      var returned =
          session.gs.complete(
              second,
              session.client,
              session.jwks,
              session.jwt,
              CLOCK.millis() + 10_000L,
              session.capacityClient,
              secondRequest);
      assertPhysicalSession(second.physicalSession(), returned);
      byte[] returnedSession = second.physicalSession();
      var serving = session.gs.servingIndexImage();
      assertThat(serving).hasSize(2);
      assertThat(session.capacityUnits()).containsExactly(2L, 0L);

      // Account settles the retained receipt, once, from its own authenticated FINAL readback.
      // Model crossing the original reconciliation cutoff between the claim and evidence write.
      // The completed FINAL read itself was made using the real clock before recovery began.
      var identity = session.capacityRequest.identity();
      var cutoff =
          session
              .dsl
              .fetchSingle(
                  "SELECT reconcile_deadline FROM account_tenant_capacity_reservations"
                      + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
                  identity.tenantId(),
                  identity.requestId(),
                  identity.admissionId())
              .get(0, java.time.OffsetDateTime.class)
              .toInstant();
      var recoveryClock = org.mockito.Mockito.mock(Clock.class);
      org.mockito.Mockito.when(recoveryClock.instant())
          .thenReturn(cutoff.minusMillis(1), cutoff.minusMillis(1), cutoff);
      session.restartCapacityServerWithRetirement(recoveryClock);
      net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownOwner
              .ReceiptDelivery
          account =
              receipt ->
                  session.capacityClient.retireFinalized(
                      receipt,
                      net.firedevops.firemud.gamesession.OperationDeadline.start(
                          CLOCK, CLOCK.millis() + 10_000L));
      // A wrong FINAL session cannot consume the genuine receipt's first delivery.
      var original = receipts.getFirst();
      String hash = original.finalSessionSha256();
      var wrongSession =
          new net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt(
              original.receiptId(),
              original.execution(),
              original.bindingGeneration(),
              (hash.startsWith("0") ? "1" : "0") + hash.substring(1),
              original.leaseId(),
              original.leaseFence(),
              original.leaseEvidenceSha256());
      assertThatThrownBy(() -> account.deliver(wrongSession))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS));
      assertThat(session.capacityUnits()).containsExactly(1L, 1L);

      dueAgain(session, first.transitionId(), "RECEIPT");
      var receiptOwner = session.gs.teardown(account, CLOCK, true);
      assertThat(receiptOwner.resumeUnfinished()).isZero();
      assertThat(session.teardownState(first.transitionId())).isEqualTo("TERMINAL");
      assertThat(receiptOwner.resumeReceiptDelivery()).isZero();
      assertThat(session.teardownState(first.transitionId())).isEqualTo("RETIRED");
      assertNoRetry(session, first.transitionId());
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
      // A lost acknowledgement redelivers the same receipt; a different one for it conflicts.
      account.deliver(receipts.getFirst());
      var evidence =
          session.dsl.fetchSingle(
              "SELECT recovery_attempt_number, outcome, observed_at"
                  + " FROM account_tenant_capacity_recovery_evidence"
                  + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?"
                  + " AND admission_attempt_id = ?",
              identity.tenantId(),
              identity.requestId(),
              identity.admissionId(),
              session.capacityRequest.admissionAttemptId());
      assertThat(evidence.get("recovery_attempt_number", Integer.class)).isOne();
      assertThat(evidence.get("outcome", String.class)).isEqualTo("COMMITTED");
      assertThat(evidence.get("observed_at", java.time.OffsetDateTime.class).toInstant())
          .isEqualTo(cutoff);
      assertThatThrownBy(() ->
              account.deliver(
                  new net.firedevops.firemud.common.account.capacity
                      .FinalizedCapacityTerminalReceipt(
                      UUID.randomUUID(),
                      original.execution(),
                      original.bindingGeneration(),
                      original.finalSessionSha256(),
                      original.leaseId(),
                      original.leaseFence(),
                      original.leaseEvidenceSha256())))
          .isInstanceOf(RuntimeException.class);
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
      assertThat(
              session
                  .dsl
                  .fetchSingle(
                      "SELECT count(*) FROM account_tenant_capacity_reservations WHERE state ="
                          + " 'FINALIZED'")
                  .get(0, Long.class))
          .isOne();

      // Repeating the first LOGOUT never touches the character's current admission.
      assertThat(session.gs.teardown(account, CLOCK, true).end(first.transitionId()))
          .isEqualTo(
              net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown.Outcome.ENDED);
      assertThat(second.physicalSession()).containsExactly(returnedSession);
      assertThat(session.gs.servingIndexImage()).isEqualTo(serving);

      // An admission nobody logged out of is ended once its session continuity is over and its
      // player is not connected.
      assertThat(session.gs.teardown(account, CLOCK, true).resumeUnfinished()).isZero();
      assertThat(second.physicalSession()).containsExactly(returnedSession);
      var later = Clock.offset(CLOCK, Duration.ofHours(1));
      session.gs.connectedPlayers(returned.transitionId());
      assertThat(session.gs.teardown(account, later, true).resumeUnfinished()).isZero();
      assertThat(second.physicalSession()).containsExactly(returnedSession);
      session.gs.connectedPlayers();
      var expiry = session.gs.teardown(account, later, true);
      assertThat(expiry.resumeUnfinished()).isZero();
      assertThat(session.teardownState(returned.transitionId())).isEqualTo("TERMINAL");
      assertThat(expiry.resumeReceiptDelivery()).isZero();
      assertThat(session.teardownState(returned.transitionId())).isEqualTo("RETIRED");
      assertNoRetry(session, returned.transitionId());
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(session.capacityUnits()).containsExactly(0L, 0L);
      assertThat(session.gs.prepareReturningAdmission("third").generation())
          .isGreaterThan(second.generation());
    }
  }

  @Test
  void aLostFinalReplyIsRecoveredWithoutItsLoginAndTheCharacterPlaysAgain() throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      assertThatThrownBy(() ->
              session.gs.completeWithLostOriginalAdmissionCommit(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .hasRootCauseMessage("Controlled loss of original admission SQL commit reply");
      byte[] applied = session.gs.physicalSession();
      assertThat(session.transitionStatus()).isEqualTo("PROVISIONAL");
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("unsettled"))
          .isInstanceOf(RuntimeException.class);
      session.restartCapacityServerWithRetirement();

      // A restarted process holds no connection, credential or attempt, only durable state.
      var restarted = session.gs.teardown(session.accountRetirement(), CLOCK, true);
      assertThat(restarted.resumeUnfinished()).isZero();
      assertThat(session.transitionStatus()).isEqualTo("COMMITTED");
      assertNoRetry(session, session.gs.decisionId());
      assertThat(session.gs.physicalSession()).containsExactly(applied);
      // The recovered admission still occupies its character until its continuity is over.
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("still-admitted"))
          .isInstanceOf(RuntimeException.class);

      var later = Clock.offset(CLOCK, Duration.ofHours(1));
      var expiry = session.gs.teardown(session.accountRetirement(), later, true);
      assertThat(expiry.resumeUnfinished()).isZero();
      assertThat(session.teardownState(session.gs.decisionId())).isEqualTo("TERMINAL");
      assertThat(expiry.resumeReceiptDelivery()).isZero();
      assertThat(session.teardownState(session.gs.decisionId())).isEqualTo("RETIRED");
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(session.capacityUnits()).containsExactly(0L, 0L);

      var second = session.gs.prepareReturningAdmission("returning");
      var secondRequest = session.prepareSecondCapacityRequest(second);
      var returned = completeSecond(session, second, secondRequest);
      assertPhysicalSession(second.physicalSession(), returned);
    }
  }

  @Test
  void logoutOfAnAppliedFinalWhoseReplyWasLostReallyEndsIt() throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      assertThatThrownBy(() ->
              session.gs.completeWithLostOriginalAdmissionCommit(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .hasRootCauseMessage("Controlled loss of original admission SQL commit reply");
      session.restartCapacityServerWithRetirement();

      assertThat(
              session
                  .gs
                  .teardown(session.accountRetirement(), CLOCK, true)
                  .end(session.gs.decisionId()))
          .isEqualTo(
              net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown.Outcome.ENDED);
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(session.gs.prepareReturningAdmission("returning").generation())
          .isGreaterThan(session.gs.generation());
    }
  }

  @Test
  void aFinalThatNeverRanIsClosedOnlyAfterItsLeaseAndNeverCountsAsAdmitted() throws Exception {
    try (Session session = new Session(CLOCK, 2, 4, true)) {
      byte[] candidate = session.gs.physicalSession();
      assertThatThrownBy(() ->
              session.gs.completeWithCallerLostBeforeFinalRan(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .hasStackTraceContaining("Controlled loss of the caller before FINAL");
      assertThat(session.executionStatus()).isEqualTo("AUTHORIZED");
      UUID original = session.gs.decisionId();

      // While the original lease lives its caller may still finish it, so nothing is decided.
      // The lease lives at most fifteen seconds, so a slow run may not see it alive.
      var early = Clock.offset(CLOCK, Duration.ofMinutes(-1));
      var beforeExpiry = session.gs.teardown(session.accountRetirement(), early, true);
      assertThatThrownBy(() -> beforeExpiry.end(original)).isInstanceOf(RuntimeException.class);
      assertThat(beforeExpiry.resumeUnfinished()).isOne();
      assertThat(session.executionStatus()).isEqualTo("AUTHORIZED");

      var later = Clock.offset(CLOCK, Duration.ofHours(1));
      var afterExpiry = session.gs.teardown(session.accountRetirement(), later, true);
      dueAgain(session, original, "FINAL");
      assertThat(afterExpiry.resumeUnfinished()).isZero();
      assertThat(session.executionStatus()).isEqualTo("CLOSED");
      assertNoRetry(session, original);
      assertThat(session.transitionStatus()).isEqualTo("PROVISIONAL");
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThat(afterExpiry.end(original))
          .isEqualTo(
              net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown.Outcome
                  .NOT_ADMITTED);
      // A delayed caller can no longer admit it.
      assertThatThrownBy(session::complete).isInstanceOf(RuntimeException.class);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      // Account has not aborted the original, so its character stays fenced.
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("no-abort-proof"))
          .isInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void anExpiredAttemptIsSettledWithoutItsLoginAndTheCharacterPlaysAgain() throws Exception {
    try (Session session = playableDevSession()) {
      UUID attempt = session.gs.decisionId();
      var owner = session.gs.expiredSettlement(session.client);
      // Setup may already have consumed the short lease's entire lifetime. Wait for expiry
      // without attempting settlement before the deadline.
      session.awaitLeaseExpiry(session.lease);
      assertThat(owner.excludesAdmission(attempt)).isFalse();
      // An attempt that recorded no binding has nothing left that could be admitted.
      assertThat(owner.excludesAdmission(UUID.randomUUID())).isTrue();
      assertThat(session.transitionStatus()).isEqualTo("PROVISIONAL");

      // Account answers only Game Session, and only for the exact lease and its transition.
      try (var world = session.leaseClient("world-client")) {
        assertAccountRefuses(
            world, session.lease, attempt, UUID.randomUUID(), Status.Code.PERMISSION_DENIED);
      }
      assertAccountRefuses(
          session.client,
          session.lease,
          UUID.randomUUID(),
          UUID.randomUUID(),
          Status.Code.UNAVAILABLE);
      assertAccountRefuses(
          session.client,
          session.alteredLease(),
          attempt,
          UUID.randomUUID(),
          Status.Code.UNAVAILABLE);
      assertThat(session.expirySettlements()).isZero();

      // The process stops after Game Session decided: still fenced, and FINAL can never win.
      var stopped =
          session.gs.expiredSettlement(
              session.client,
              () -> {
                throw new IllegalStateException("Controlled stop before Account");
              });
      assertThatThrownBy(() -> stopped.settle(attempt))
          .hasMessage("Controlled stop before Account");
      assertThat(owner.excludesAdmission(attempt)).isTrue();
      assertThat(session.transitionStatus()).isEqualTo("ABORTED");
      assertThatThrownBy(session::complete).isInstanceOf(RuntimeException.class);
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("undecided"))
          .isInstanceOf(RuntimeException.class);

      // A restarted process has only the durable rows and needs no login credential.
      session.gs.expiredSettlement(session.client).sweep();
      assertThat(session.expirySettlements()).isOne();
      assertThat(session.gs.servingIndexImage()).isEmpty();
      // The region is still handed over although this attempt ended inside it.
      assertThat(session.gs.isSettledRegionTopologyReadable(attempt)).isTrue();
      byte[] closed = session.gs.physicalSession();
      session.gs.expiredSettlement(session.client).settle(attempt);
      assertThat(session.expirySettlements()).isOne();
      assertThat(session.gs.physicalSession()).isEqualTo(closed);
      assertThatThrownBy(session::complete).isInstanceOf(RuntimeException.class);

      var second = session.gs.prepareReturningAdmission("returning");
      var returned = completeSecond(session, second, session.prepareSecondCapacityRequest(second));
      byte[] serving = second.physicalSession();
      assertPhysicalSession(serving, returned);

      // An admitted attempt is ended only by its own teardown, however old its lease is.
      session.awaitLeaseExpiry(second.lease());
      assertThatThrownBy(() -> owner.settle(second.decisionId()))
          .isInstanceOf(RuntimeException.class);
      owner.settleExpired(second.candidate());
      owner.sweep();
      assertThat(owner.excludesAdmission(second.decisionId())).isFalse();
      assertThat(second.physicalSession()).containsExactly(serving);
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
    }
  }

  @Test
  void anAbortWhoseReplyWasLostIsSettledAndKeepsItsOwnCleanupIdentity() throws Exception {
    try (Session session = playableDevSession()) {
      session.awaitLeaseExpiry(session.lease);
      session.gs.expiredSettlement(session.client).settleExpired(session.gs.candidate());

      var attempt = session.gs.prepareReturningAdmission("aborted");
      var lease =
          session
              .client
              .acquire(
                  attempt.requestId(),
                  session.jwt,
                  attempt.candidate(),
                  session.gs.target(),
                  attempt.generation())
              .originalLeaseEvidence();
      attempt.install(lease);
      // Account commits the abort, but Game Session never sees the answer.
      byte[] exact = lease.canonicalJson().getBytes(StandardCharsets.UTF_8);
      var aborted = session.client.abort(session.jwt, exact, attempt.decisionId());
      assertThat(aborted.orphanCleanupId()).isNotNull();
      assertThat(session.expirySettlements()).isOne();

      session.awaitLeaseExpiry(lease);
      var owner = session.gs.expiredSettlement(session.client);
      owner.sweep();
      assertThat(owner.excludesAdmission(attempt.decisionId())).isTrue();
      // The first settlement stands; another one for the same attempt is refused.
      assertAccountRefuses(
          session.client, lease, attempt.decisionId(), UUID.randomUUID(), Status.Code.UNAVAILABLE);
      assertThat(session.expirySettlements()).isEqualTo(2);
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(session.client.abort(session.jwt, exact, attempt.decisionId()).orphanCleanupId())
          .isEqualTo(aborted.orphanCleanupId());

      var last = session.gs.prepareReturningAdmission("last");
      var admitted = completeSecond(session, last, session.prepareSecondCapacityRequest(last));
      assertPhysicalSession(last.physicalSession(), admitted);
    }
  }

  @Test
  void attemptsLostBeforeAccountCommittedTheirLeaseAreSettledToo() throws Exception {
    try (Session session = playableDevSession()) {
      // A negative settlement check must not scan retained reservations across all tenants.
      var guardIndex =
          session.dsl.fetchSingle(
              """
              SELECT indisvalid, indnkeyatts, pg_get_indexdef(indexrelid, 1, true) AS first_key,
                     pg_get_indexdef(indexrelid, 2, true) AS second_key,
                     pg_get_expr(indpred, indrelid) AS predicate
                FROM pg_index
               WHERE indexrelid = 'account_capacity_reservation_expiry_guard_idx'::regclass
                 AND indrelid = 'account_tenant_capacity_reservations'::regclass
              """);
      assertThat(guardIndex.get("indisvalid", Boolean.class)).isTrue();
      assertThat(guardIndex.get("indnkeyatts", Integer.class)).isEqualTo(2);
      assertThat(guardIndex.get("first_key", String.class)).isEqualTo("request_id");
      assertThat(guardIndex.get("second_key", String.class)).isEqualTo("admission_id");
      assertThat(guardIndex.get("predicate", String.class))
          .contains("state", "'RESERVED'", "'FINALIZED'")
          .doesNotContain("'RELEASED'", "'QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION'");
      session.awaitLeaseExpiry(session.lease);
      // PLAY settles the fenced character on demand.
      session.gs.expiredSettlement(session.client).settleExpired(session.gs.candidate());

      // Lost after Account issued the lease and before Game Session retained it.
      var leased = session.gs.prepareReturningAdmission("leased");
      var unretained =
          session
              .client
              .acquire(
                  leased.requestId(),
                  session.jwt,
                  leased.candidate(),
                  session.gs.target(),
                  leased.generation())
              .originalLeaseEvidence();
      session.awaitLeaseExpiry(unretained);
      assertThatThrownBy(
              () -> session.gs.expiredSettlement(session.client).settle(leased.decisionId()))
          .isInstanceOf(RuntimeException.class);
      session.awaitPreparationExpiry(leased.decisionId());
      session.gs.expiredSettlement(session.client).sweep();
      assertThat(session.leaseState(leased.requestId())).isEqualTo("PENDING");

      // Lost after the candidate and its indexes were written and before Account committed.
      var installed = session.gs.prepareReturningAdmission("installed");
      var pending =
          session
              .client
              .acquire(
                  installed.requestId(),
                  session.jwt,
                  installed.candidate(),
                  session.gs.target(),
                  installed.generation())
              .originalLeaseEvidence();
      installed.install(pending);
      session.awaitLeaseExpiry(pending);
      session.gs.expiredSettlement(session.client).sweep();
      assertThat(session.leaseState(installed.requestId())).isEqualTo("ABORTED");
      var late =
          session.client.finalizeLease(
              session.jwt,
              pending.canonicalJson().getBytes(StandardCharsets.UTF_8),
              installed.decisionId());
      assertThat(late.state())
          .isEqualTo(
              net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec
                  .State.ABORTED);
      assertThat(session.gs.servingIndexImage()).isEmpty();

      var last = session.gs.prepareReturningAdmission("last");
      var admitted = completeSecond(session, last, session.prepareSecondCapacityRequest(last));
      assertPhysicalSession(last.physicalSession(), admitted);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"capacity_commit", "capacity_authorize"})
  void aFinalHeldAcrossItsSettlementNeverAdmits(String heldAfter) throws Exception {
    try (Session session = playableDevSession();
        var caller = Executors.newVirtualThreadPerTaskExecutor()) {
      UUID attempt = session.gs.decisionId();
      var held = new java.util.concurrent.CountDownLatch(1);
      var settled = new java.util.concurrent.CountDownLatch(1);
      var running =
          caller.submit(() ->
              session.completeObserving(step -> {
                if (heldAfter.equals(step)) {
                  held.countDown();
                  awaitLatch(settled);
                }
              }));
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      try {
        assertThat(session.capacityUnits()).containsExactly(1L, 0L);
        session.awaitLeaseExpiry(session.lease);
        // An authorized FINAL is closed by its own owner, after Account's reservation is over too.
        session.awaitReservationExpiry();
        session.gs.expiredSettlement(session.client).settle(attempt);
      } finally {
        settled.countDown();
      }
      assertThatThrownBy(() -> running.get(20, TimeUnit.SECONDS))
          .isInstanceOf(java.util.concurrent.ExecutionException.class);
      assertThat(session.transitionStatus()).isEqualTo("ABORTED");
      assertThat(session.gs.servingIndexImage()).isEmpty();
      assertThat(session.capacityUnits()).containsExactly(0L, 0L);

      var second = session.gs.prepareReturningAdmission("returning");
      var returned = completeSecond(session, second, session.prepareSecondCapacityRequest(second));
      assertPhysicalSession(second.physicalSession(), returned);
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
    }
  }

  @Test
  void anAdmissionMayTakeLongerThanItsNestedOperations() throws Exception {
    try (Session session = playableDevSession()) {
      var resumed = new AtomicLong();
      session.completeObserving(step -> {
        // Measure from inside admission so setup cannot consume the intended delay.
        if (step.equals("capacity_authorize")) {
          long resumeAt =
              CLOCK.millis() + net.firedevops.firemud.gamesession.OperationDeadline.MAX_MILLIS + 1;
          resumed.set(resumeAt);
          sleepUntil(resumeAt);
        }
      });
      assertThat(resumed.get()).isPositive();
      assertThat(CLOCK.millis()).isGreaterThanOrEqualTo(resumed.get());
      assertThat(session.transitionStatus()).isEqualTo("COMMITTED");
      assertThat(session.capacityUnits()).containsExactly(1L, 0L);
      assertThat(session.gs.lastLineage()).isEqualTo(lineage(session.genesis()));
    }
  }

  @Test
  void theLeaseEndsAnAdmissionBeforeItsOwnLimit() throws Exception {
    try (Session session = playableDevSession()) {
      // Less of the lease is left than the admission may take by itself.
      long expiry = Long.parseLong((String) session.lease.carrier().get("expiresAt"));
      sleepUntil(expiry - 6_500);
      long started = System.nanoTime();
      var held = new java.util.concurrent.atomic.AtomicBoolean();
      assertThatThrownBy(() ->
              session.completeObserving(step -> {
                if (!step.equals("capacity_commit")) return;
                held.set(true);
                sleepUntil(expiry + 50);
              }))
          .isInstanceOf(RuntimeException.class);
      assertThat(held).isTrue();
      assertThat(System.nanoTime() - started)
          .isLessThan(
              TimeUnit.MILLISECONDS.toNanos(
                  net.firedevops.firemud.gamesession.OperationDeadline.FINAL_ADMISSION_MAX_MILLIS));
      assertThat(session.transitionStatus()).isEqualTo("PROVISIONAL");
    }
  }

  @Test
  void exactFinalCapturedAtRedisDispatchIsRefusedAfterSettlement() throws Exception {
    try (Session session = playableDevSession()) {
      UUID attempt = session.gs.decisionId();
      var captured =
          new java.util.concurrent.atomic.AtomicReference<
              CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.DelayedFinal>();
      assertThatThrownBy(() ->
              session.gs.completeCapturingFinal(
                  delayed -> {
                    if (!captured.compareAndSet(null, delayed)) {
                      delayed.close();
                      throw new AssertionError("FINAL dispatch was captured twice");
                    }
                  },
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .isInstanceOf(RuntimeException.class);
      try (var delayed = captured.get()) {
        assertThat(delayed).as("FINAL reached the actual EVALSHA dispatch boundary").isNotNull();
        assertThat(session.capacityUnits()).containsExactly(1L, 0L);
        session.awaitLeaseExpiry(session.lease);
        session.awaitReservationExpiry();
        session.gs.expiredSettlement(session.client).settle(attempt);
        assertThat(session.transitionStatus()).isEqualTo("ABORTED");
        assertThat(session.gs.servingIndexImage()).isEmpty();
        assertThat(session.capacityUnits()).containsExactly(0L, 0L);

        // Release the exact already-authorized request without repeating any local check.
        assertThat(delayed.dispatch()).isIn(-1L, 7L);
        assertThat(session.transitionStatus()).isEqualTo("ABORTED");
        assertThat(session.gs.servingIndexImage()).isEmpty();
        assertThat(session.capacityUnits()).containsExactly(0L, 0L);

        var second = session.gs.prepareReturningAdmission("returning");
        var returned =
            completeSecond(session, second, session.prepareSecondCapacityRequest(second));
        assertPhysicalSession(second.physicalSession(), returned);
        assertThat(session.capacityUnits()).containsExactly(1L, 0L);
      }
    }
  }

  @Test
  void aFinalThatAppliedFirstIsNeverSettled() throws Exception {
    try (Session session = playableDevSession();
        var caller = Executors.newVirtualThreadPerTaskExecutor()) {
      UUID attempt = session.gs.decisionId();
      var applied = new java.util.concurrent.CountDownLatch(1);
      var refused = new java.util.concurrent.CountDownLatch(1);
      var running =
          caller.submit(() ->
              session.completeObserving(step -> {
                if ("final_write".equals(step)) {
                  applied.countDown();
                  awaitLatch(refused);
                }
              }));
      assertThat(applied.await(10, TimeUnit.SECONDS)).isTrue();
      byte[] admitted = session.gs.physicalSession();
      var owner = session.gs.expiredSettlement(session.client);
      try {
        assertThat(session.transitionStatus()).isEqualTo("PROVISIONAL");
        session.awaitLeaseExpiry(session.lease);
        assertThatThrownBy(() -> owner.settle(attempt)).isInstanceOf(RuntimeException.class);
        owner.sweep();
      } finally {
        refused.countDown();
      }
      try {
        running.get(20, TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException lateCaller) {
        // The held caller may find its own deadline over; the admission itself stands.
      }
      assertThat(owner.excludesAdmission(attempt)).isFalse();
      assertThat(session.transitionStatus()).isEqualTo("COMMITTED");
      assertThat(session.expirySettlements()).isZero();
      assertThat(session.gs.physicalSession()).containsExactly(admitted);
      assertThatThrownBy(() -> session.gs.prepareReturningAdmission("still-admitted"))
          .isInstanceOf(RuntimeException.class);
    }
  }

  private static void sleepUntil(long epochMillis) {
    try {
      Thread.sleep(Math.max(0, epochMillis - CLOCK.millis()));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private static void awaitLatch(java.util.concurrent.CountDownLatch latch) {
    try {
      if (!latch.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("Latch timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private static void assertAccountRefuses(
      AccountGameplayAdmissionLeaseClient caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      UUID transitionId,
      UUID settlementId,
      Status.Code expected) {
    assertThatThrownBy(() -> caller.settleExpired(lease, transitionId, settlementId))
        .satisfies(
            failure -> assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(expected));
  }

  @Test
  void anIssuerCutoffRefusesAnAdmittedPlayerWithoutTouchingTheRetainedFinal() throws Exception {
    try (Session session = session()) {
      var admitted = session.complete();
      byte[] retained = session.gs.physicalSession();
      assertPhysicalSession(retained, admitted);
      var cutoff = session.gs.issuerCutoff();
      String open = cutoff.readExistingOpen();
      assertThat(cutoff.readExistingOpen()).isEqualTo(open);
      assertThatThrownBy(cutoff::readExistingOpenWithoutRedis).isInstanceOf(RuntimeException.class);
      assertThat(cutoff.readExistingOpen()).isEqualTo(open);

      // The issuer-wide control moves first; this admission's own barrier is still physically OPEN.
      cutoff.begin();
      assertThatThrownBy(cutoff::readExistingOpen).isInstanceOf(RuntimeException.class);
      cutoff.closeEveryTarget();
      assertThatThrownBy(cutoff::readExistingOpen).isInstanceOf(RuntimeException.class);
      assertThat(session.gs.physicalSession()).containsExactly(retained);
      assertThat(session.transitionStatus()).isEqualTo("COMMITTED");
    }
  }

  @Test
  void historicalFinalReceiptSettlesTheSameHoldAfterPhysicalFinalAndPreCommitSqlFailure()
      throws Exception {
    try (Session session = session()) {
      byte[] candidate = session.gs.physicalSession();
      assertThatThrownBy(() ->
              session.gs.completeWithLostOriginalAdmissionCommit(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .isInstanceOf(IllegalStateException.class)
          .hasRootCauseMessage("Controlled loss of original admission SQL commit reply");

      byte[] finalSession = session.gs.physicalSession();
      assertThat(finalSession).isNotNull().isNotEqualTo(candidate);
      var physical =
          tools.jackson.databind.json.JsonMapper.builder().build().readTree(finalSession);
      assertThat(physical.path("schemaVersion").asInt()).isEqualTo(2);
      assertThat(physical.path("admissionState").asText()).isEqualTo("COMPLETE");
      var transition =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT status, original_new_final_session_sha256 FROM"
                      + " game_session_canonical_binding_transition WHERE transition_id = ?",
                  session.gs.decisionId());
      assertThat(transition.get("status", String.class)).isEqualTo("PROVISIONAL");
      assertThat(transition.get("original_new_final_session_sha256", String.class)).isNull();
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_original_new_capacity_execution WHERE"
                          + " transition_id = ?",
                      session.gs.decisionId())
                  .get(0, String.class))
          .isEqualTo("AUTHORIZED");

      var reservation =
          session.capacityClient.commit(session.capacityRequest, CLOCK.millis() + 5_000L);
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      var usage =
          session.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid ="
                  + " ? AND owner_service = 'game-session-service'",
              reservation.identity().tenantId());
      assertThat(usage.get("held_units", Long.class)).isOne();
      assertThat(usage.get("used_units", Long.class)).isZero();

      assertThatThrownBy(() ->
              session.capacityRead.readExact(
                  session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5)))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Original NEW capacity execution is unavailable");
              });

      assertThatThrownBy(() ->
              session.capacityRead.readHistoricalFinal(
                  session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5)))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Original NEW capacity execution is unavailable");
              });

      var recovery =
          new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
              session.capacityOwner,
              session.dsl,
              session.capacityRead,
              session.capacityRead,
              CLOCK);
      var beforeFence = recovery.reconcileHistoricalFinal(session.capacityRequest);
      assertThat(beforeFence.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      assertThat(beforeFence.reservationId()).isEqualTo(reservation.reservationId());
      assertThat(beforeFence.admissionAttemptId()).isEqualTo(reservation.admissionAttemptId());
      assertThat(beforeFence.capacityRearmFence()).isEqualTo(reservation.capacityRearmFence());
      var unresolvedUsage =
          session.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid ="
                  + " ? AND owner_service = 'game-session-service'",
              reservation.identity().tenantId());
      assertThat(unresolvedUsage.get("held_units", Long.class)).isOne();
      assertThat(unresolvedUsage.get("used_units", Long.class)).isZero();

      var firstEvidence =
          session.dsl.fetchSingle(
              "SELECT recovery_attempt_number, outcome, canonical_readback, readback_digest"
                  + " FROM account_tenant_capacity_recovery_evidence"
                  + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?"
                  + " AND admission_attempt_id = ?",
              reservation.identity().tenantId(),
              reservation.identity().requestId(),
              reservation.identity().admissionId(),
              reservation.admissionAttemptId());
      assertThat(firstEvidence.get("recovery_attempt_number", Integer.class)).isOne();
      assertThat(firstEvidence.get("outcome", String.class)).isEqualTo("SOURCE_UNAVAILABLE");
      assertThat(firstEvidence.get("canonical_readback", byte[].class)).isNull();
      assertThat(firstEvidence.get("readback_digest", String.class)).isNull();

      UUID fenceOperationId =
          session.gs.acquireAccountFenceAndCaptureFinal(
              session.capacityRequest, reservation, CLOCK.millis() + 5_000L);
      var frozenGameSession = session.gs.capacityStateImage();
      var frozenAccountFence = session.gs.accountAdmissionFenceImage();
      var frozenAdmission = session.durableImage();
      var historical =
          session.capacityRead.readHistoricalFinal(
              session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5));
      assertThat(historical.authenticatedOwnerWorkload()).isEqualTo(GS);
      assertThat(historical.receipt().fenceOperationId()).isEqualTo(fenceOperationId);
      assertThat(historical.receipt().execution().reservation()).isEqualTo(reservation);
      assertThat(historical.receipt().finalSessionSha256())
          .isEqualTo(
              java.util.HexFormat.of()
                  .formatHex(MessageDigest.getInstance("SHA-256").digest(finalSession)));

      var settled = recovery.reconcileHistoricalFinal(session.capacityRequest);
      assertThat(settled.state()).isEqualTo(TenantCapacityAdmission.State.FINALIZED);
      assertThat(settled.reservationId()).isEqualTo(reservation.reservationId());
      assertThat(settled.reservationFence()).isEqualTo(reservation.reservationFence());
      assertThat(settled.admissionAttemptId()).isEqualTo(reservation.admissionAttemptId());
      assertThat(settled.capacityRearmFence()).isEqualTo(reservation.capacityRearmFence());

      var replayedHistorical =
          session.capacityRead.readHistoricalFinal(
              session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5));
      assertThat(replayedHistorical).isEqualTo(historical);
      assertThat(recovery.reconcileHistoricalFinal(session.capacityRequest)).isEqualTo(settled);
      assertThatThrownBy(() ->
              session.capacityRead.readExact(
                  session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5)))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Original NEW capacity execution is unavailable");
              });

      var settledUsage =
          session.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid ="
                  + " ? AND owner_service = 'game-session-service'",
              reservation.identity().tenantId());
      assertThat(settledUsage.get("held_units", Long.class)).isZero();
      assertThat(settledUsage.get("used_units", Long.class)).isOne();
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isOne();
      assertThat(
              session
                  .dsl
                  .fetchSingle(
                      "SELECT count(*) FROM account_tenant_capacity_recovery_evidence WHERE"
                          + " admission_attempt_id = ?",
                      reservation.admissionAttemptId())
                  .get(0, Long.class))
          .isEqualTo(2L);
      assertThat(
              session
                  .dsl
                  .fetchSingle(
                      "SELECT count(*) FROM account_tenant_capacity_recovery_evidence"
                          + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?"
                          + " AND admission_attempt_id = ? AND outcome = 'SOURCE_UNAVAILABLE'",
                      reservation.identity().tenantId(),
                      reservation.identity().requestId(),
                      reservation.identity().admissionId(),
                      reservation.admissionAttemptId())
                  .get(0, Long.class))
          .isOne();
      var committedEvidence =
          session.dsl.fetchSingle(
              "SELECT canonical_readback, readback_digest FROM"
                  + " account_tenant_capacity_recovery_evidence WHERE tenant_uuid = ? AND"
                  + " request_id = ? AND admission_id = ? AND admission_attempt_id = ? AND outcome"
                  + " = 'COMMITTED'",
              reservation.identity().tenantId(),
              reservation.identity().requestId(),
              reservation.identity().admissionId(),
              reservation.admissionAttemptId());
      byte[] historicalReceipt =
          OriginalNewCapacityExecutionReadGrpcCodec.toHistoricalResponse(
                  new OriginalNewCapacityExecutionReadGrpcCodec.Selector(
                      session.capacityRequest, reservation),
                  historical.receipt())
              .toByteArray();
      var expectedReadback = new ByteArrayOutputStream();
      for (byte[] field :
          List.of(
              "account-capacity-historical-final/v1".getBytes(StandardCharsets.US_ASCII),
              historical.authenticatedOwnerWorkload().getBytes(StandardCharsets.US_ASCII),
              historicalReceipt)) {
        expectedReadback.writeBytes(
            Integer.toString(field.length).getBytes(StandardCharsets.US_ASCII));
        expectedReadback.write(':');
        expectedReadback.writeBytes(field);
      }
      byte[] retainedReadback = committedEvidence.get("canonical_readback", byte[].class);
      assertThat(retainedReadback).containsExactly(expectedReadback.toByteArray());
      assertThat(committedEvidence.get("readback_digest", String.class))
          .isEqualTo(
              java.util.HexFormat.of()
                  .formatHex(MessageDigest.getInstance("SHA-256").digest(retainedReadback)));
      assertThat(session.gs.physicalSession()).containsExactly(finalSession);
      assertThat(session.gs.capacityStateImage()).isEqualTo(frozenGameSession);
      assertThat(session.gs.accountAdmissionFenceImage()).isEqualTo(frozenAccountFence);
      assertThat(session.durableImage()).isEqualTo(frozenAdmission);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT status, original_new_final_session_sha256 FROM"
                          + " game_session_canonical_binding_transition WHERE transition_id = ?",
                      session.gs.decisionId())
                  .get("status", String.class))
          .isEqualTo("PROVISIONAL");
    }
  }

  @Test
  void retainedActualCasEvidenceStillFinalizesCapacityAfterControlledServingRetirement()
      throws Exception {
    try (Session session = session()) {
      var admitted = session.complete();
      var reservation =
          session.capacityClient.commit(session.capacityRequest, CLOCK.millis() + 5_000L);
      var before =
          session.capacityRead.readExact(
              session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5));
      session.gs.removeServingIndexesAfterCapacityRetentionForFault();
      assertThat(session.gs.physicalSession()).isNull();
      var after =
          session.capacityRead.readExact(
              session.capacityRequest, reservation, CLOCK.instant().plusSeconds(5));
      assertThat(after.disposition())
          .isEqualTo(
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .Disposition.COMMITTED);
      assertThat(after.authoritativeStateDigest())
          .isEqualTo("sha256:" + admitted.finalSessionSha256());
      assertThat(after.canonicalOwnerReadback()).containsExactly(before.canonicalOwnerReadback());
      var recovery =
          new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
              session.capacityOwner, session.dsl, session.capacityRead, CLOCK);
      assertThat(
              recovery
                  .reconcile(
                      session.capacityRequest,
                      net.firedevops.firemud.accountservice.service
                          .AccountTenantCapacityRecoveryWorker.NoCommitAction.RELEASE)
                  .state())
          .isEqualTo(
              net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                  .FINALIZED);
    }
  }

  // The obsolete combined handoff/quarantine fixture is retained in fe77ef9e.
  // Restore its full proof before activation: FireController job_a89e60ec,
  // checklist restore-3424-combined-handoff-proof.

  @Test
  void fixtureTargetResolverRefusesChangedSelectorsWithoutMutatingOwners() throws Exception {
    try (Session session = session()) {
      var before = session.durableImage();
      var request =
          CanonicalGameplayAdmissionDecisionReadGrpcCodec.toTargetResolutionRequest(
              session.targetSelector);
      for (var changed :
          java.util.List.of(
              request.toBuilder().setReadRequestUuid(0, UUID.randomUUID().toString()).build(),
              request.toBuilder().setAccountUuid(0, UUID.randomUUID().toString()).build(),
              request.toBuilder().setTenantSlug(0, "other-tenant").build(),
              request.toBuilder()
                  .setPointerVersion(
                      0,
                      Long.toString(Math.incrementExact(session.targetSelector.pointerVersion())))
                  .build())) {
        var selector =
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.parseTargetResolutionRequest(changed);
        assertThatThrownBy(() -> session.reverse.resolvePublishedRealmAdmissionTarget(selector))
            .isInstanceOfSatisfying(
                io.grpc.StatusRuntimeException.class,
                denied ->
                    assertThat(denied.getStatus().getCode())
                        .isEqualTo(io.grpc.Status.Code.FAILED_PRECONDITION));
      }
      var wrongNamespace =
          CanonicalGameplayAdmissionDecisionReadGrpcCodec.parseTargetResolutionRequest(
              request.toBuilder().setTargetNamespace(0, "other").build());
      assertThatThrownBy(() -> session.reverse.resolvePublishedRealmAdmissionTarget(wrongNamespace))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("configured namespace");
      assertThat(session.durableImage()).isEqualTo(before);
    }
  }

  @Test
  void productionEntitlementOwnerBindsTheResolvedRetainedTarget() throws Exception {
    try (Session session = session()) {
      Map<?, ?> target = (Map<?, ?>) session.capacityRequest.evidence().fields().get("target");
      assertThat(target.get("targetClass")).isEqualTo("PUBLIC_PRODUCTION");
      assertThat(target.get("targetNamespace")).isEqualTo(session.targetSelector.targetNamespace());
      assertThat(target.get("tenantId")).isEqualTo(session.targetSelector.tenantId().toString());
      assertThat(target.get("catalogRevision"))
          .isEqualTo(Long.toString(session.targetSelector.catalogRevision()));
      assertThat(target.get("pointerVersion"))
          .isEqualTo(Long.toString(session.targetSelector.pointerVersion()));
      assertThat(target.get("canonicalVersionId"))
          .isEqualTo(session.gs.target().canonicalVersionId().toString());
      assertThat(target.get("activeWorldEpoch"))
          .isEqualTo(Long.toString(session.gs.target().activeWorldEpoch()));
    }
  }

  @Test
  void capacityStateImageDetectsTtlOnlyChangeAndMissingCapacityRefusalPreservesIt()
      throws Exception {
    try (Session session = session()) {
      byte[] candidate = session.gs.physicalSession();
      assertMissingCapacityRefusalPreservesOwnerState(session, candidate);

      var before = new java.util.TreeMap<>(session.gs.capacityStateImage());
      String changedKey = session.gs.setPhysicalSessionExpiryForFault();
      var after = new java.util.TreeMap<>(session.gs.capacityStateImage());
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThat(before).containsKey(changedKey);
      assertThat(after).containsKey(changedKey);
      assertThat(after.get(changedKey)).isNotEqualTo(before.get(changedKey));
      before.remove(changedKey);
      after.remove(changedKey);
      assertThat(after).isEqualTo(before);

      assertMissingCapacityRefusalPreservesOwnerState(session, candidate);
    }
  }

  private static void assertMissingCapacityRefusalPreservesOwnerState(
      Session session, byte[] candidate) {
    var physical = session.gs.capacityStateImage();
    String capacity = session.capacityImage();
    String decisions = session.capacityDecisionImage();
    assertThatThrownBy(() ->
            session.gs.complete(
                session.client,
                session.jwks,
                session.jwt,
                System.currentTimeMillis() + 10_000L,
                session.capacityClient,
                null))
        .isInstanceOf(IllegalStateException.class);
    assertThat(session.gs.capacityStateImage()).isEqualTo(physical);
    assertThat(session.capacityImage()).isEqualTo(capacity);
    assertThat(session.capacityDecisionImage()).isEqualTo(decisions);
    assertThat(session.gs.physicalSession()).containsExactly(candidate);
    assertThat(session.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    assertThat(session.capacityCommitRpcCalls).hasValue(0);
    assertThat(session.gs.finalReadCalls()).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"catalogRevision", "pointerVersion", "activeWorldEpoch", "canonicalVersionId"})
  void changedTargetSnapshotRefusesBeforeAccountCapacityCommitment(String field) throws Exception {
    try (Session session = session()) {
      session.capacityCommitRpcCalls.set(0);
      var original = session.capacityRequest;
      var target = (Map<?, ?>) original.evidence().fields().get("target");
      String changedValue =
          field.equals("canonicalVersionId")
              ? UUID.randomUUID().toString()
              : Long.toString(Math.incrementExact(Long.parseLong((String) target.get(field))));
      var changed =
          session.retainControlledEvaluation(true, null, Map.of(field, changedValue), null);
      changed.requireStructurallyValid();
      assertThat(changed.context()).isEqualTo(original.context());
      assertThat(changed.evidence().fields().get("authorityTuple"))
          .isEqualTo(original.evidence().fields().get("authorityTuple"));
      String capacityBefore = session.capacityImage();
      var gsBefore = session.gs.capacityStateImage();
      byte[] candidate = session.gs.physicalSession();
      assertThatThrownBy(() ->
              session.gs.complete(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  changed))
          .isInstanceOf(IllegalStateException.class)
          .hasCauseInstanceOf(IllegalStateException.class)
          .hasRootCauseMessage("Original NEW capacity execution is indeterminate");
      assertThat(session.capacityImage()).isEqualTo(capacityBefore);
      assertThat(session.gs.capacityStateImage()).isEqualTo(gsBefore);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThat(session.gs.finalReadCalls()).isZero();
      assertThat(session.capacityCommitRpcCalls)
          .as("Account capacity commit RPC calls")
          .hasValue(0);
      assertThat(
              session.dsl.fetchCount(
                  org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
          .isZero();
    }
  }

  @Test
  void mismatchedCapacityRequestRefusesBeforeAccountCommit() throws Exception {
    try (Session session = session()) {
      var original = session.capacityRequest;
      var mismatched =
          new TenantCapacityAdmission.Request(
                  new TenantCapacityAdmission.Identity(
                      original.identity().tenantId(),
                      original.identity().requestId(),
                      UUID.randomUUID()),
                  original.admissionAttemptId(),
                  original.capacityRearmFence(),
                  original.targetNamespace(),
                  original.context(),
                  original.operation(),
                  original.priorShape(),
                  original.requestedShape(),
                  original.evidence(),
                  original.capacityDelta(),
                  null)
              .withDigest();
      mismatched.requireStructurallyValid();
      String capacityBefore = session.capacityImage();
      var gsBefore = session.gs.capacityStateImage();
      for (int attempt = 0; attempt < 2; attempt++) {
        assertThatThrownBy(() ->
                session.gs.complete(
                    session.client,
                    session.jwks,
                    session.jwt,
                    System.currentTimeMillis() + 10_000L,
                    session.capacityClient,
                    mismatched))
            .isInstanceOf(IllegalStateException.class);
        assertThat(session.capacityImage()).isEqualTo(capacityBefore);
        assertThat(session.gs.capacityStateImage()).isEqualTo(gsBefore);
        assertThat(session.gs.finalReadCalls()).isZero();
        assertThat(session.capacityCommitRpcCalls)
            .as("Account capacity commit RPC calls")
            .hasValue(0);
      }

      // A structurally valid non-creating observation reaches the real Account policy owner.
      var denied = session.retainControlledEvaluation(false, null);
      denied.requireStructurallyValid();
      String beforeDenial = session.capacityImage();
      String beforeDenialDecision = session.capacityDecisionImage();
      byte[] candidate = session.gs.physicalSession();
      assertThatThrownBy(() ->
              session.gs.complete(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  denied))
          .isInstanceOfSatisfying(
              CapacityRefusedException.class,
              failure -> assertThat(failure.code()).isEqualTo(Failure.TENANT_BILLING_BLOCKED));
      assertThat(session.capacityImage()).isEqualTo(beforeDenial);
      assertThat(session.capacityDecisionImage()).isEqualTo(beforeDenialDecision);
      assertProvisionalUnchanged(session, candidate);
    }
    try (Session session = session()) {
      var request = session.capacityRequest;
      byte[] candidate = session.gs.physicalSession();
      var fault =
          session.gs.commitBeforeOwnerReplacement(
              session.capacityClient, request, System.currentTimeMillis() + 10_000L);
      fault.reservation().requireBinding(request);
      assertThat(fault.reservation().state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      String committedCapacity = session.capacityImage();
      var retainedGs = session.gs.capacityStateImage();
      assertThatThrownBy(fault.replaceOwner()::run)
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .hasMessageContaining("Unsettled Account send prevents region owner replacement");
      assertThat(session.capacityImage()).isEqualTo(committedCapacity);
      assertThat(session.gs.capacityStateImage()).isEqualTo(retainedGs);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThat(session.gs.finalReadCalls()).isZero();
    }
  }

  @Test
  void exactOriginalFinishesAfterNoDispatchAndAfterItsAppliedFinalLostTheSqlCommit()
      throws Exception {
    try (Session session = session()) {
      byte[] candidate = session.gs.physicalSession();
      assertThatThrownBy(() ->
              session.gs.complete(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() - 1L,
                  session.capacityClient,
                  session.capacityRequest))
          .isInstanceOf(IllegalStateException.class);
      assertThat(session.gs.physicalSession()).containsExactly(candidate);
      assertThat(session.capacityCommitRpcCalls).hasValue(0);

      assertThatThrownBy(() ->
              session.gs.completeWithLostOriginalAdmissionCommit(
                  session.client,
                  session.jwks,
                  session.jwt,
                  System.currentTimeMillis() + 10_000L,
                  session.capacityClient,
                  session.capacityRequest))
          .hasRootCauseMessage("Controlled loss of original admission SQL commit reply");
      byte[] applied = session.gs.physicalSession();
      assertThat(applied).isNotEqualTo(candidate);
      assertThat(session.genesis().confirmationReadbackSha256()).isNull();
      int commits = session.capacityCommitRpcCalls.get();

      // The repeated original observes its applied FINAL and only then commits and confirms it.
      var recovered = session.complete();
      assertConfirmed(recovered, session.genesis());
      assertThat(session.gs.physicalSession()).containsExactly(applied);
      assertThat(session.capacityCommitRpcCalls).hasValue(commits);
      String confirmed = session.durableImage();
      assertThat(session.complete()).isEqualTo(recovered);
      assertThat(session.durableImage()).isEqualTo(confirmed);
      assertThat(session.gs.physicalSession()).containsExactly(applied);
    }
  }

  @Test
  void twoPlayersAreAdmittedUnderOneRegionGrantAndEachReplaysOnlyItsOwnFinal() throws Exception {
    try (Session session = new Session(CLOCK, 2, 2, true)) {
      var first = session.complete();
      byte[] firstSession = session.gs.physicalSession();
      var regionFences = regionFenceImage(session);

      var second = session.gs.prepareSecondAdmission();
      var secondRequest = session.prepareSecondCapacityRequest(second);
      var admitted = completeSecond(session, second, secondRequest);
      assertThat(admitted.transitionId()).isEqualTo(second.decisionId());
      byte[] secondSession = second.physicalSession();
      assertPhysicalSession(secondSession, admitted);

      assertThat(session.complete()).isEqualTo(first);
      assertThat(completeSecond(session, second, secondRequest)).isEqualTo(admitted);
      assertThat(session.gs.physicalSession()).containsExactly(firstSession);
      assertThat(second.physicalSession()).containsExactly(secondSession);
      assertThat(regionFenceImage(session)).isEqualTo(regionFences);
    }
  }

  private static CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.Receipt
      completeSecond(
          Session session,
          CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.SecondAdmission second,
          TenantCapacityAdmission.Request request) {
    return session.gs.complete(
        second,
        session.client,
        session.jwks,
        session.jwt,
        CLOCK.millis() + 10_000L,
        session.capacityClient,
        request);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void actualPostActiveSqlConfirmationLossRecoversThroughFreshProtectedFinalRead(
      boolean transferToSuccessor) throws Exception {
    try (Session session = session();
        OriginalNewCredential before = session.issue()) {
      byte[] handle = before.opaqueRebindHandle();
      try {
        session.installConfirmationFault();
        try {
          Throwable failure = catchThrowable(session::complete);
          assertThat(failure).isInstanceOf(IllegalStateException.class);
          if (!session.confirmationFaultReached()) {
            throw new AssertionError("SQL confirmation trigger was not reached", failure);
          }
        } finally {
          session.removeConfirmationFault();
        }
        Genesis unconfirmed = session.genesis();
        assertThat(unconfirmed.confirmedAdmissionAtMillis()).isNull();
        assertThat(unconfirmed.confirmedContinuityExpiresAtMillis()).isNull();
        assertThat(unconfirmed.confirmationReadbackSha256()).isNull();
        assertThat(unconfirmed.tokenHash()).isEqualTo(before.tokenSha256());
        ActiveRegistryReadback active =
            session.registry.requireExactOriginalNewActiveRecord(unconfirmed);
        assertThat(session.gs.finalReadCalls()).isOne();
        byte[] committedSession = session.gs.physicalSession();
        var physical =
            tools.jackson.databind.json.JsonMapper.builder().build().readTree(committedSession);
        assertThat(physical.path("schemaVersion").asInt()).isEqualTo(2);
        assertThat(physical.path("admissionState").asText()).isEqualTo("COMPLETE");
        String gsReceipt = session.gsReceiptImage();
        int originalCapacityCommits = session.capacityCommitRpcCalls.get();
        if (transferToSuccessor) {
          session.gs.handoffOriginalRegion(System.currentTimeMillis() + 5_000L);
        }
        session.restartAccount();
        var original = session.capacityRequest;
        var otherAttempt =
            new TenantCapacityAdmission.Request(
                    original.identity(),
                    UUID.randomUUID(),
                    original.capacityRearmFence(),
                    original.targetNamespace(),
                    original.context(),
                    original.operation(),
                    original.priorShape(),
                    original.requestedShape(),
                    original.evidence(),
                    original.capacityDelta(),
                    null)
                .withDigest();
        assertThatThrownBy(() -> session.complete(otherAttempt))
            .isExactlyInstanceOf(IllegalStateException.class);
        assertThat(session.gs.finalReadCalls()).isOne();
        assertThat(session.genesis().confirmationReadbackSha256()).isNull();
        assertThat(session.gsReceiptImage()).isEqualTo(gsReceipt);
        var changedOriginal = session.retainControlledEvaluation(true, "0");
        assertThat(changedOriginal.admissionAttemptId()).isEqualTo(original.admissionAttemptId());
        assertThat(changedOriginal.mutationDigest()).isNotEqualTo(original.mutationDigest());
        assertThatThrownBy(() -> session.complete(changedOriginal))
            .isExactlyInstanceOf(IllegalStateException.class);
        assertThat(session.gs.finalReadCalls()).isOne();
        assertThat(session.genesis().confirmationReadbackSha256()).isNull();
        assertThat(session.gsReceiptImage()).isEqualTo(gsReceipt);
        var recovered = session.complete();
        assertConfirmed(recovered, session.genesis());
        assertThat(session.capacityCommitRpcCalls).hasValue(originalCapacityCommits);
        assertThat(session.gs.finalReadCalls()).isEqualTo(2);
        assertThat(MessageDigest.isEqual(session.gs.physicalSession(), committedSession)).isTrue();
        assertThat(session.gsReceiptImage()).isEqualTo(gsReceipt);
        assertSameRegistry(
            active, session.registry.requireExactOriginalNewActiveRecord(session.genesis()));
        try (OriginalNewCredential replay = session.issue()) {
          assertSameCredential(before, replay, handle);
        }
        String confirmed = session.durableImage();
        assertThat(session.complete()).isEqualTo(recovered);
        assertThat(session.durableImage()).isEqualTo(confirmed);
        assertThat(session.gs.finalReadCalls()).isEqualTo(2);
      } finally {
        Arrays.fill(handle, (byte) 0);
      }
    }
  }

  @Test
  void missingActualInitialBarrierRefusesWithoutRecreatingOpenOrAdmittingCandidate()
      throws Exception {
    try (Session session = session();
        OriginalNewCredential before = session.issue()) {
      byte[] candidate = session.gs.physicalSession();
      session.gs.removeInitialBarrierForFault();
      String beforeRows = session.durableImage();
      String beforeCapacity = session.capacityImage();
      int commitsBefore = session.capacityCommitRpcCalls.get();
      assertThatThrownBy(session::complete).isInstanceOf(IllegalStateException.class);
      // No capacity side effect either: no commit RPC and unchanged Account capacity state.
      assertThat(session.capacityCommitRpcCalls).hasValue(commitsBefore);
      assertThat(session.capacityImage()).isEqualTo(beforeCapacity);
      assertThat(session.gs.initialBarrierAbsent()).isTrue();
      assertThat(MessageDigest.isEqual(session.gs.physicalSession(), candidate)).isTrue();
      assertThat(session.durableImage()).isEqualTo(beforeRows);
      assertThat(session.gs.finalReadCalls()).isZero();
      assertThat(session.genesis().tokenHash()).isEqualTo(before.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_canonical_binding_transition WHERE"
                          + " transition_id = ?",
                      session.gs.decisionId())
                  .get(0, String.class))
          .isEqualTo("PROVISIONAL");
    }
  }

  @Test
  void freshRetainedNonCreatingEvaluationIsPolicyDeniedWithoutOwnerMutation() throws Exception {
    try (Session session = session()) {
      var denied = session.retainControlledEvaluation(false, null);
      assertThat(denied.evidence().permitsCreation()).isFalse();
      byte[] candidate = session.gs.physicalSession();
      assertThat(candidate).isNotNull();
      String before = session.capacityImage() + session.durableImage();
      String beforeDecision = session.capacityDecisionImage();
      for (int attempt = 0; attempt < 2; attempt++) {
        CapacityRefusedException failure =
            assertThrows(
                CapacityRefusedException.class,
                () -> session.capacityClient.commit(denied, CLOCK.millis() + 5_000L));
        assertThat(failure.code()).isEqualTo(Failure.TENANT_BILLING_BLOCKED);
        assertThat(session.capacityImage() + session.durableImage()).isEqualTo(before);
        assertThat(session.capacityDecisionImage()).isEqualTo(beforeDecision);
        assertProvisionalUnchanged(session, candidate);
      }
    }
  }

  // The fresh owner path takes the account row lock after retained-decision lookup;
  // sequential replay never takes it. A second waiter may queue behind the first waiter.
  private static void awaitCompetingFreshAccountDecisions(Connection connection, int blocker)
      throws InterruptedException, SQLException {
    var inspector = DSL.using(connection, SQLDialect.POSTGRES);
    // Both RPCs have five-second deadlines; keep three seconds for the winner to commit and the
    // loser to retry its serializable transaction.
    long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    for (long remaining = expiry - System.nanoTime();
        remaining > 0L;
        remaining = expiry - System.nanoTime()) {
      connection.setNetworkTimeout(
          Runnable::run, (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
      long waiting =
          inspector
              .fetchSingle(
                  "WITH RECURSIVE blocked(pid) AS (SELECT CAST(? AS integer) UNION"
                      + " SELECT activity.pid FROM pg_stat_activity activity JOIN blocked parent"
                      + " ON parent.pid = ANY(pg_blocking_pids(activity.pid))"
                      + " WHERE activity.datname = current_database())"
                      + " SELECT count(*) FROM blocked WHERE pid <> ?",
                  blocker,
                  blocker)
              .get(0, Long.class);
      if (waiting >= 2) return;
      TimeUnit.NANOSECONDS.sleep(
          Math.min(TimeUnit.MILLISECONDS.toNanos(10), Math.max(0, expiry - System.nanoTime())));
    }
    throw new AssertionError("Both fresh Account decisions did not wait on the held owner row");
  }

  @Test
  void zeroQuotaRetainsOnlyTheExactAccountDenialAndReplaysIt() throws Exception {
    try (Session session = session()) {
      session.provisionOriginRefusalBudget(1);
      var request = session.retainControlledEvaluation(true, "0");
      assertThat(request.evidence().permitsCreation()).isTrue();
      assertThat(request.evidence().quota()).isZero();
      byte[] candidate = session.gs.physicalSession();
      assertThat(candidate).isNotNull();
      String before = session.capacityImage() + session.durableImage();
      UUID denialId;
      try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
        java.util.concurrent.Callable<CapacityRefusedException> deny =
            () ->
                assertThrows(
                    CapacityRefusedException.class,
                    () -> session.capacityClient.commit(request, CLOCK.millis() + 5_000L));
        java.util.concurrent.Future<CapacityRefusedException> first;
        java.util.concurrent.Future<CapacityRefusedException> second;
        var player = (TenantCapacityAdmission.PlayerContext) request.context();
        try (var inspector = session.account.dataSource.getConnection();
            var holder = session.account.dataSource.getConnection()) {
          holder.setAutoCommit(false);
          var locked = DSL.using(holder, SQLDialect.POSTGRES);
          assertThat(
                  locked.fetchOne(
                      "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE",
                      player.accountId()))
              .isNotNull();
          int blocker = locked.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
          first = callers.submit(deny);
          second = callers.submit(deny);
          try {
            awaitCompetingFreshAccountDecisions(inspector, blocker);
            assertThat(first.isDone()).isFalse();
            assertThat(second.isDone()).isFalse();
          } finally {
            holder.rollback();
          }
        }
        denialId = assertExactAccountQuotaDenial(session, request, first.get(6, TimeUnit.SECONDS));
        var repeated = second.get(6, TimeUnit.SECONDS);
        assertThat(repeated.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
        assertThat(repeated.durableDenialId()).isEqualTo(denialId);
      }
      String retainedDecision = session.capacityDecisionImage();
      assertThrows(
          net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository
              .CapacityException.class,
          () ->
              session.serializable.execute(status ->
                  new AccountCapacityRefusalBudgetRepository(session.dsl)
                      .requireReady(request.identity().tenantId(), 1, 1)));
      session.serializable.executeWithoutResult(status ->
          new AccountCapacityRefusalBudgetRepository(session.dsl)
              .provision(request.identity().tenantId(), 1));
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedDecision);
      var replay =
          assertThrows(
              CapacityRefusedException.class,
              () -> session.capacityClient.commit(request, CLOCK.millis() + 5_000L));
      assertThat(replay.durableDenialId()).isEqualTo(denialId);
      assertThat(session.capacityRequest.evidence().quota()).isPositive();
      assertCapacityFailure(
          assertThrows(
              StatusRuntimeException.class,
              () ->
                  session.capacityClient.commit(session.capacityRequest, CLOCK.millis() + 5_000L)),
          Status.Code.ALREADY_EXISTS,
          "IDEMPOTENCY_CONFLICT");
      assertThat(session.capacityImage() + session.durableImage()).isEqualTo(before);
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedDecision);
      assertProvisionalUnchanged(session, candidate);
    }
  }

  @Test
  void actualCoordinatorSettlesTheLastActiveSlotAndReplaysTheDenialWithoutAccountCapacityRpc()
      throws Exception {
    try (Session session = session(CLOCK, 1, 2);
        OriginalNewCredential credential = session.issue()) {
      session.provisionOriginRefusalBudget(1);
      var request = session.retainControlledEvaluation(true, "0");
      String capacityBefore = session.capacityImage();
      String transitionBefore = session.gsReceiptImage();
      byte[] candidate = session.gs.physicalSession();

      var denial = assertThrows(CapacityRefusedException.class, () -> session.complete(request));
      UUID denialId = assertExactAccountQuotaDenial(session, request, denial);
      String retainedDecision = session.capacityDecisionImage();
      var charge =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT * FROM game_session_capacity_evidence_charge WHERE"
                      + " admission_attempt_id=?",
                  request.admissionAttemptId());
      assertThat(charge.get("account_denial_id", UUID.class)).isEqualTo(denialId);
      assertThat(charge.get("tenant_id", UUID.class)).isEqualTo(request.identity().tenantId());
      assertThat(charge.get("admission_id", UUID.class))
          .isEqualTo(request.identity().admissionId());
      assertThat(charge.get("mutation_digest", String.class)).isEqualTo(request.mutationDigest());
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FILTER (WHERE account_denial_id IS NULL) AS active,"
                          + " count(*) AS retained FROM game_session_capacity_evidence_charge"
                          + " WHERE tenant_id=?",
                      request.identity().tenantId())
                  .intoMap())
          .containsEntry("active", 0L)
          .containsEntry("retained", 1L);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                  .get(0, Long.class))
          .isZero();
      var settledState = new java.util.TreeMap<>(session.gs.capacityStateImage());
      var settledLeases = session.gs.capacityLeaseOwnerImage();
      var settledWithoutLeaseValues = withoutLeaseValues(settledState);
      var regionFences = regionFenceImage(session);
      assertThat(settledState.keySet())
          .noneMatch(key -> key.startsWith("redis:session:game:capacity-execution:"));

      session.stopCapacityServer();
      int commitsBefore = session.capacityCommitRpcCalls.get();
      int outcomeReadsBefore = session.capacityOutcomeRpcCalls.get();
      var replay = assertThrows(CapacityRefusedException.class, () -> session.complete(request));
      // A settled denial replays locally: no capacity RPC is even attempted.
      assertThat(session.capacityCommitRpcCalls).hasValue(commitsBefore);
      assertThat(session.capacityOutcomeRpcCalls).hasValue(outcomeReadsBefore);
      assertThat(replay.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
      assertThat(replay.durableDenialId()).isEqualTo(denialId);
      assertThat(session.capacityImage()).isEqualTo(capacityBefore);
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedDecision);
      assertThat(session.gsReceiptImage()).isEqualTo(transitionBefore);
      var replayState = new java.util.TreeMap<>(session.gs.capacityStateImage());
      assertThat(withoutLeaseValues(replayState)).isEqualTo(settledWithoutLeaseValues);
      assertThat(session.gs.capacityLeaseOwnerImage()).isEqualTo(settledLeases);
      assertThat(regionFenceImage(session)).isEqualTo(regionFences);
      assertThat(session.gs.finalReadCalls()).isZero();
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertProvisionalUnchanged(session, candidate);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void localSettlementRollbackPreservesAccountRefusalAndAllowsExactRetry(boolean openExpired)
      throws Exception {
    try (Session session = session(CLOCK, 1, 2);
        OriginalNewCredential credential = session.issue()) {
      session.provisionCapacityRefusalBudget();
      var request = session.retainControlledEvaluation(true, "0");
      byte[] candidate = session.gs.physicalSession();
      var sql = session.gs.dsl();
      sql.execute("CREATE SEQUENCE controlled_settlement_rollback_attempt");
      sql.execute(
          "CREATE FUNCTION controlled_settlement_rollback() RETURNS trigger LANGUAGE plpgsql"
              + " AS $$ BEGIN PERFORM nextval('controlled_settlement_rollback_attempt');"
              + " RAISE EXCEPTION 'controlled settlement rollback'; END; $$");
      sql.execute(
          "CREATE TRIGGER controlled_settlement_rollback BEFORE UPDATE"
              + " ON game_session_capacity_evidence_charge FOR EACH ROW"
              + " WHEN (OLD.account_denial_id IS NULL AND NEW.account_denial_id IS NOT NULL)"
              + " EXECUTE FUNCTION controlled_settlement_rollback()");
      UUID denialId;
      try {
        var refusal = assertThrows(CapacityRefusedException.class, () -> session.complete(request));
        denialId = assertExactAccountQuotaDenial(session, request, refusal);
        assertThat(
                session.capacityClient.readRetainedAdmissionDenial(
                    request, CLOCK.millis() + 5_000L))
            .isEqualTo(
                new TenantCapacityAdmissionGrpcCodec.Refusal(
                    Failure.CAPACITY_QUOTA_EXCEEDED, denialId));
        assertThat(
                sql.fetchSingle("SELECT is_called FROM controlled_settlement_rollback_attempt")
                    .get(0, Boolean.class))
            .isTrue();
        assertThat(
                sql.fetchSingle(
                        "SELECT account_denial_id FROM game_session_capacity_evidence_charge WHERE"
                            + " admission_attempt_id=?",
                        request.admissionAttemptId())
                    .get(0, UUID.class))
            .isNull();
        assertThat(
                sql.fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                    .get(0, Long.class))
            .isZero();
        assertProvisionalUnchanged(session, candidate);
      } finally {
        sql.execute(
            "DROP TRIGGER controlled_settlement_rollback ON game_session_capacity_evidence_charge");
        sql.execute("DROP FUNCTION controlled_settlement_rollback()");
        sql.execute("DROP SEQUENCE controlled_settlement_rollback_attempt");
      }
      var beforeRetry = session.capacityDecisionImage();
      int commitsBefore = session.capacityCommitRpcCalls.get();
      int outcomeReadsBefore = session.capacityOutcomeRpcCalls.get();
      int reservationReadsBefore = session.capacityReservationRpcCalls.get();
      // Before or after OPEN expiry, the retry settles and replays the exact retained denial
      // without a second commit.
      var replay =
          assertThrows(
              CapacityRefusedException.class,
              () -> {
                if (openExpired) {
                  session.gs.completeAfterInitialOpenWindow(
                      session.client, session.jwks, session.jwt, session.capacityClient, request);
                } else {
                  session.complete(request);
                }
              });
      if (openExpired) assertThat(session.gs.initialBarrierAbsent()).isTrue();
      assertThat(session.capacityCommitRpcCalls).hasValue(commitsBefore);
      assertThat(replay.durableDenialId()).isEqualTo(denialId);
      // Either retry asks Account for the exact outcome before reading OPEN.
      assertThat(session.capacityOutcomeRpcCalls).hasValue(outcomeReadsBefore + 1);
      assertThat(session.capacityReservationRpcCalls).hasValue(reservationReadsBefore);
      assertThat(session.capacityDecisionImage()).isEqualTo(beforeRetry);
      assertThat(
              sql.fetchSingle(
                      "SELECT account_denial_id FROM game_session_capacity_evidence_charge WHERE"
                          + " admission_attempt_id=?",
                      request.admissionAttemptId())
                  .get(0, UUID.class))
          .isEqualTo(denialId);
      assertProvisionalUnchanged(session, candidate);
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
    }
  }

  @Test
  void retainedChargeWaitsForExactPositiveAccountOutcomeBeforeFinalAdmission() throws Exception {
    try (Session session = session()) {
      var request = session.capacityRequest;
      byte[] candidate = session.gs.physicalSession();
      session.gs.prechargeCapacityForControlledRecovery(request, CLOCK);
      var held = session.gs.capacityStateImage();
      session.gs.prechargeCapacityForControlledRecovery(request, CLOCK);
      assertThat(session.gs.capacityStateImage()).isEqualTo(held);
      session.gs.claimCapacitySendForControlledRecovery(request, CLOCK);
      var claimed = session.gs.capacityStateImage();

      var observed = new DropFirstCapacityCommitResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED);
      session.startCapacityClient(observed.channels());

      var unknownDenial =
          assertThrows(
              StatusRuntimeException.class,
              () ->
                  session.gs.settlePredecessorDenial(
                      session.client, session.jwks, session.capacityClient, request, CLOCK));
      assertCapacityFailure(unknownDenial, Status.Code.UNAVAILABLE, "ENTITLEMENT_UNAVAILABLE");
      assertThat(session.gs.capacityStateImage()).isEqualTo(claimed);

      // Account has no decision yet: the outcome read is unavailable, not a typed denial.
      var absent = assertThrows(IllegalStateException.class, () -> session.complete(request));
      assertThat(absent).isNotInstanceOf(CapacityRefusedException.class);
      assertThat(absent.getCause()).isInstanceOf(StatusRuntimeException.class);
      assertCapacityFailure(
          (StatusRuntimeException) absent.getCause(),
          Status.Code.UNAVAILABLE,
          "ENTITLEMENT_UNAVAILABLE");
      assertThat(observed.calls.get()).isZero();
      assertThat(observed.outcomeReads.get()).isEqualTo(2);
      assertThat(session.gs.capacityStateImage()).isEqualTo(claimed);
      assertProvisionalUnchanged(session, candidate);

      // Deliver the original request whose precharge the fixture retained.
      var reservation = session.capacityClient.commit(request, CLOCK.millis() + 5_000L);
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      reservation.requireBinding(request);
      var retained =
          session.dsl.fetchSingle(
              "SELECT reservation_id, reservation_fence, admission_attempt_id, mutation_digest FROM"
                  + " account_tenant_capacity_reservations WHERE tenant_uuid=? AND request_id=? AND"
                  + " admission_id=?",
              request.identity().tenantId(),
              request.identity().requestId(),
              request.identity().admissionId());
      assertThat(reservation.reservationId()).isEqualTo(retained.get("reservation_id", UUID.class));
      assertThat(reservation.reservationFence())
          .isEqualTo(retained.get("reservation_fence", Long.class));
      assertThat(reservation.admissionAttemptId())
          .isEqualTo(retained.get("admission_attempt_id", UUID.class));
      assertThat(reservation.mutationDigest())
          .isEqualTo(retained.get("mutation_digest", String.class));
      String retainedReservation = session.capacityImage();
      String retainedOrigin = session.capacityDecisionImage();

      var positiveIsNotDenial =
          assertThrows(
              StatusRuntimeException.class,
              () ->
                  session.gs.settlePredecessorDenial(
                      session.client, session.jwks, session.capacityClient, request, CLOCK));
      assertThat(positiveIsNotDenial.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN);
      assertThat(session.gs.capacityStateImage()).isEqualTo(claimed);
      assertProvisionalUnchanged(session, candidate);

      // The delayed commitment completes admission: physical COMPLETE session and confirmed
      // Account issuance for this attempt.
      var receipt = session.complete(request);
      assertConfirmed(receipt, session.genesis());
      assertPhysicalSession(session.gs.physicalSession(), receipt);
      assertThat(observed.calls.get()).isOne();
      // The retry recovers the reservation through retained reads only, never a second commit.
      assertThat(observed.outcomeReads.get()).isEqualTo(4);
      assertThat(observed.reservationReads.get()).isZero();
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedOrigin);
      assertThat(session.capacityImage()).isEqualTo(retainedReservation);
    }
  }

  @Test
  void lostSuccessfulCapacityCommitReusesExactReservationWithoutAnotherCommit() throws Exception {
    try (Session session = session();
        OriginalNewCredential credential = session.issue()) {
      var request = session.capacityRequest;
      var fault = new DropFirstCapacityCommitResponse(request, null);
      var recoveredReservation =
          new java.util.concurrent.atomic.AtomicReference<TenantCapacityAdmission.Result>();
      fault.beforeOutcomeDelivery =
          response ->
              recoveredReservation.set(
                  TenantCapacityAdmissionGrpcCodec.requireResponse(request, response));
      session.startCapacityClient(fault.channels());
      byte[] candidate = session.gs.physicalSession();

      var uncertain = assertThrows(IllegalStateException.class, () -> session.complete(request));
      assertThat(uncertain).isNotInstanceOf(CapacityRefusedException.class);
      assertThat(uncertain.getCause())
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              status ->
                  assertThat(status.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
      assertThat(fault.successfullyDropped.get()).isTrue();
      assertThat(fault.calls.get()).isOne();
      assertThat(fault.outcomeReads.get()).isZero();
      var reservation = fault.observedReservation.get();
      assertThat(reservation).isNotNull();
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      reservation.requireBinding(request);

      var charge =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT account_denial_id, account_denial_kind, mutation_digest"
                      + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                  request.admissionAttemptId());
      assertThat(charge.get("account_denial_id", UUID.class)).isNull();
      assertThat(charge.get("account_denial_kind", String.class)).isNull();
      assertThat(charge.get("mutation_digest", String.class)).isEqualTo(request.mutationDigest());
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertProvisionalUnchanged(session, candidate);
      String retainedReservation = session.capacityImage();
      String retainedOrigin = session.capacityDecisionImage();

      var recovered = session.complete(request);
      assertConfirmed(recovered, session.genesis());
      assertThat(fault.calls.get()).isOne();
      // The possible send recovers through exactly one retained read, never a second commit.
      assertThat(fault.reservationReads.get()).isZero();
      assertThat(fault.outcomeReads.get()).isOne();
      assertThat(recoveredReservation.get()).isEqualTo(reservation);
      // Game Session retained the recovered reservation, not only Account's reply.
      var execution =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT reservation_id, reservation_fence"
                      + " FROM game_session_original_new_capacity_execution"
                      + " WHERE admission_attempt_id=?",
                  request.admissionAttemptId());
      assertThat(execution.get("reservation_id", UUID.class))
          .isEqualTo(reservation.reservationId());
      assertThat(execution.get("reservation_fence", Long.class))
          .isEqualTo(reservation.reservationFence());
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedOrigin);
      assertThat(session.capacityImage()).isEqualTo(retainedReservation);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lostCommittedQuotaResponseKeepsReserveUntilExactRetry(boolean afterOpen) throws Exception {
    try (Session session = session(CLOCK, 1, 2);
        OriginalNewCredential credential = session.issue()) {
      session.provisionCapacityRefusalBudget();
      var request = session.retainControlledEvaluation(true, "0");
      var fault = new DropFirstCapacityCommitResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED);
      // Preserve the real TLS server and channel setup; inject caller-side transport loss only.
      session.startCapacityClient(fault.channels());
      byte[] candidate = session.gs.physicalSession();
      String capacityBefore = session.capacityImage();
      String transitionsBefore = session.gsReceiptImage();

      var uncertain = assertThrows(IllegalStateException.class, () -> session.complete(request));
      assertThat(uncertain).isNotInstanceOf(CapacityRefusedException.class);
      assertThat(uncertain.getCause())
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              status -> {
                assertThat(status.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(status.getTrailers()).isNotNull();
                assertThat(status.getTrailers().keys()).isEmpty();
              });
      assertThat(fault.successfullyDropped.get()).isTrue();
      assertThat(fault.calls.get()).isEqualTo(1);
      assertThat(fault.reservationReads.get()).isZero();
      assertThat(fault.outcomeReads.get()).isZero();
      UUID committedId = fault.observedDenial.get();
      assertThat(committedId).isNotNull();
      String decision = session.capacityDecisionImage();
      var accountDenial =
          session.dsl.fetchSingle(
              "SELECT * FROM account_capacity_origin_decisions WHERE admission_attempt_id=?",
              request.admissionAttemptId());
      assertThat(accountDenial.get("decision_id", UUID.class)).isEqualTo(committedId);
      assertThat(accountDenial.get("decision", String.class)).isEqualTo("NO_ACCEPT");
      assertThat(accountDenial.get("refusal_code", String.class))
          .isEqualTo("CAPACITY_QUOTA_EXCEEDED");
      assertThat(accountDenial.get("canonical_payload", byte[].class))
          .containsExactly(CapacityAdmissionDigest.preimage(request));
      var active =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT account_denial_id, tenant_id, admission_id, mutation_digest"
                      + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?",
                  request.admissionAttemptId());
      assertThat(active.get("tenant_id", UUID.class)).isEqualTo(request.identity().tenantId());
      assertThat(active.get("admission_id", UUID.class))
          .isEqualTo(request.identity().admissionId());
      assertThat(active.get("account_denial_id", UUID.class)).isNull();
      assertThat(active.get("mutation_digest", String.class)).isEqualTo(request.mutationDigest());
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                  .get(0, Long.class))
          .isZero();
      assertThat(session.capacityImage()).isEqualTo(capacityBefore);
      assertThat(session.gsReceiptImage()).isEqualTo(transitionsBefore);
      assertProvisionalUnchanged(session, candidate);

      // Restart the Account capacity receiver with a fresh owner and client. The exact
      // denial must come from the retained database row after the lost response.
      session.stopCapacityServer();
      session.capacityOwner = session.account.capacityOwner(CLOCK);
      session.startCapacityServer();
      session.startCapacityClient(fault.channels());

      if (afterOpen) session.gs.removeInitialBarrierForFault();
      assertThat(session.gs.initialBarrierAbsent()).isEqualTo(afterOpen);
      // Advance only the coordinator clock in the expired-OPEN case.
      Clock retryClock = afterOpen ? Clock.offset(CLOCK, Duration.ofSeconds(60)) : CLOCK;
      var exactRetry =
          assertThrows(
              CapacityRefusedException.class,
              () ->
                  session.gs.completeWithCoordinatorClock(
                      session.client,
                      session.jwks,
                      session.jwt,
                      retryClock.millis() + 10_000L,
                      session.capacityClient,
                      request,
                      retryClock));
      assertThat(session.gs.initialBarrierAbsent()).isEqualTo(afterOpen);
      assertThat(assertExactAccountQuotaDenial(session, request, exactRetry))
          .isEqualTo(committedId);
      assertThat(fault.calls.get()).isEqualTo(1);
      assertThat(fault.reservationReads.get()).isZero();
      assertThat(fault.outcomeReads.get()).isEqualTo(1);
      assertThat(session.capacityDecisionImage()).isEqualTo(decision);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT account_denial_id FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      request.admissionAttemptId())
                  .get(0, UUID.class))
          .isEqualTo(committedId);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM game_session_capacity_evidence_charge"
                          + " WHERE tenant_id=? AND account_denial_id IS NULL",
                      request.identity().tenantId())
                  .get(0, Long.class))
          .isZero();

      session.stopCapacityServer();
      var replay =
          assertThrows(
              CapacityRefusedException.class,
              () ->
                  session.gs.completeWithCoordinatorClock(
                      session.client,
                      session.jwks,
                      session.jwt,
                      retryClock.millis() + 10_000L,
                      session.capacityClient,
                      request,
                      retryClock));
      assertThat(replay.durableDenialId()).isEqualTo(committedId);
      assertThat(fault.calls.get()).isEqualTo(1);
      assertThat(fault.reservationReads.get()).isZero();
      assertThat(fault.outcomeReads.get()).isEqualTo(1);
      assertThat(session.capacityDecisionImage()).isEqualTo(decision);
      assertThat(session.capacityImage()).isEqualTo(capacityBefore);
      assertThat(session.gsReceiptImage()).isEqualTo(transitionsBefore);
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertProvisionalUnchanged(session, candidate);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void predecessorDenialSettlementRequiresCurrentReserveFence(boolean attemptOwnerReplacement)
      throws Exception {
    try (Session session = session(CLOCK, 1, 2);
        OriginalNewCredential credential = session.issue()) {
      session.provisionCapacityRefusalBudget();
      var request = session.retainControlledEvaluation(true, "0");
      var fault = new DropFirstCapacityCommitResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED);
      session.startCapacityClient(fault.channels());
      // Claim the original Game Session send and deliver exactly one request to Account.
      session.gs.claimCapacitySendForControlledRecovery(request, CLOCK);
      var lostResponse =
          assertThrows(
              StatusRuntimeException.class,
              () -> session.capacityClient.commit(request, CLOCK.millis() + 5_000L));
      assertThat(lostResponse.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(fault.successfullyDropped.get()).isTrue();
      UUID denialId = fault.observedDenial.get();
      assertExactAccountDenial(session, request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId);

      String accountBefore = session.capacityImage() + session.capacityDecisionImage();
      assertThat(session.gs.capacityLeaseOwnerImage()).hasSize(1);
      var fencesBefore = regionFenceImage(session);
      assertThat(fencesBefore).hasSize(1);
      String chargeSql =
          "SELECT selected_owner_fence, account_denial_id, account_denial_kind"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      String replaceFence =
          "UPDATE game_session_region_runtime_status r SET"
              + " executor_fence = r.executor_fence + 1 FROM"
              + " game_session_canonical_binding_region_bridge_obligation b"
              + " WHERE b.transition_id = ? AND r.tenant_id = b.tenant_id"
              + " AND r.game_instance_id = b.game_instance_id AND"
              + " r.region_id = b.region_id AND r.executor_fence = ?";
      var activeCharge = session.gs.dsl().fetchSingle(chargeSql, request.admissionAttemptId());
      assertThat(activeCharge.get("selected_owner_fence", Long.class))
          .isEqualTo(fencesBefore.getFirst());
      assertThat(activeCharge.get("account_denial_id")).isNull();
      assertThat(activeCharge.get("account_denial_kind")).isNull();

      // Intercept the authenticated read response after the Account SELECT, before gRPC
      // delivers it to the coordinator. A region owner replacement must remain held while the
      // Account send is unsettled, so the current reserve fence cannot move in this gap.
      var delivery = new CompletableFuture<TenantCapacityAdmissionGrpcCodec.Refusal>();
      var replacementRefused = new AtomicInteger();
      fault.beforeOutcomeDelivery =
          response -> {
            try {
              var denial =
                  TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response)
                      .orElseThrow();
              if (attemptOwnerReplacement) {
                assertThatThrownBy(() ->
                        session
                            .gs
                            .dsl()
                            .execute(
                                replaceFence, session.gs.decisionId(), fencesBefore.getFirst()))
                    .isInstanceOf(org.jooq.exception.DataAccessException.class)
                    .hasMessageContaining(
                        "Unsettled Account send prevents region owner replacement");
                replacementRefused.incrementAndGet();
              }
              delivery.complete(denial);
            } catch (RuntimeException | AssertionError failure) {
              delivery.completeExceptionally(failure);
            }
          };
      Clock afterOpen = Clock.offset(CLOCK, Duration.ofSeconds(60));
      session.gs.removeInitialBarrierForFault();
      session.gs.expirePrivateRegionGrantForFault();
      assertThat(session.gs.capacityLeaseOwnerImage()).isEmpty();
      var result =
          session.gs.settlePredecessorDenial(
              session.client, session.jwks, session.capacityClient, request, afterOpen);
      var expected =
          new TenantCapacityAdmissionGrpcCodec.Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denialId);
      assertThat(delivery.get(1, TimeUnit.SECONDS)).isEqualTo(expected);
      assertThat(result).isEqualTo(expected);
      assertThat(session.gs.initialBarrierAbsent()).isTrue();
      assertThat(replacementRefused.get()).isEqualTo(attemptOwnerReplacement ? 1 : 0);
      assertThat(regionFenceImage(session)).isEqualTo(fencesBefore);
      assertThat(session.gs.capacityLeaseOwnerImage()).isEmpty();
      var settled = session.gs.dsl().fetchSingle(chargeSql, request.admissionAttemptId());
      assertThat(settled.get("account_denial_id", UUID.class)).isEqualTo(denialId);
      assertThat(settled.get("account_denial_kind", String.class))
          .isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED.name());
      assertThat(fault.calls.get()).isOne();
      assertThat(fault.outcomeReads.get()).isOne();
      assertThat(session.capacityImage() + session.capacityDecisionImage())
          .isEqualTo(accountBefore);
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertThat(session.gs.finalReadCalls()).isZero();
      if (attemptOwnerReplacement) {
        assertThat(
                session
                    .gs
                    .dsl()
                    .execute(replaceFence, session.gs.decisionId(), fencesBefore.getFirst()))
            .isOne();
      }
    }
  }

  @Test
  void lostExpiredEvaluationDenialSettlesThroughReadOnlyRecoveryAndReplaysOffline()
      throws Exception {
    try (Session session = session(CLOCK, 1, 2);
        OriginalNewCredential credential = session.issue()) {
      session.provisionCapacityRefusalBudget();
      byte[] candidate = session.gs.physicalSession();
      var request = session.capacityRequest;
      String unchangedCapacity = session.capacityImage();
      String transition = session.gsReceiptImage();
      String chargeSql =
          "SELECT account_denial_id, account_denial_kind, mutation_digest"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      var fault = dropExpiredCapacityDenial(session, request);
      UUID denialId = fault.observedDenial.get();
      assertExactAccountDenial(session, request, Failure.CAPACITY_EVALUATION_EXPIRED, denialId);
      assertThat(session.gs.dsl().fetchSingle(chargeSql, request.admissionAttemptId()).intoMap())
          .containsEntry("account_denial_id", null)
          .containsEntry("account_denial_kind", null)
          .containsEntry("mutation_digest", request.mutationDigest());

      session.stopCapacityServer();
      session.capacityOwner = session.account.capacityOwner(CLOCK);
      session.startCapacityServer();
      session.startCapacityClient(fault.channels());
      String retainedDecision = session.capacityDecisionImage();
      Clock afterOpen = Clock.offset(CLOCK, Duration.ofSeconds(60));
      Runnable retry =
          () ->
              session.gs.completeWithCoordinatorClock(
                  session.client,
                  session.jwks,
                  session.jwt,
                  afterOpen.millis() + 10_000L,
                  session.capacityClient,
                  request,
                  afterOpen);
      var recovered = assertThrows(CapacityRefusedException.class, retry::run);
      assertThat(recovered.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
      assertThat(recovered.durableDenialId()).isEqualTo(denialId);
      var settled = session.gs.dsl().fetchSingle(chargeSql, request.admissionAttemptId()).intoMap();
      assertThat(settled)
          .containsEntry("account_denial_id", denialId)
          .containsEntry("account_denial_kind", Failure.CAPACITY_EVALUATION_EXPIRED.name())
          .containsEntry("mutation_digest", request.mutationDigest());
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                  .get(0, Long.class))
          .isZero();

      session.stopCapacityServer();
      var offline = assertThrows(CapacityRefusedException.class, retry::run);
      assertThat(offline.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
      assertThat(offline.durableDenialId()).isEqualTo(denialId);
      assertThat(fault.calls.get()).isOne();
      assertThat(fault.outcomeReads.get()).isOne();
      assertThat(session.gs.dsl().fetchSingle(chargeSql, request.admissionAttemptId()).intoMap())
          .isEqualTo(settled);
      assertThat(session.capacityImage()).isEqualTo(unchangedCapacity);
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedDecision);
      assertThat(session.gsReceiptImage()).isEqualTo(transition);
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertThat(session.genesis().confirmedAdmissionAtMillis()).isNull();
      assertProvisionalUnchanged(session, candidate);
    }
  }

  @Test
  void expiryWithoutRefusalBudgetKeepsExactGameSessionReserveUnsettled() throws Exception {
    try (Session session = session();
        OriginalNewCredential credential = session.issue();
        var worker = Executors.newSingleThreadExecutor();
        var lock = session.account.dataSource.getConnection();
        var inspector = session.account.dataSource.getConnection()) {
      // Exercise the real Game Session client, mTLS transport, and Account owner SQL on this
      // worker before measuring the lock wait. The non-creating request leaves no charge.
      var warmup = session.retainControlledEvaluation(false, null);
      assertThatThrownBy(
              () -> worker.submit(() -> session.complete(warmup)).get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(CapacityRefusedException.class)
          .hasStackTraceContaining("TENANT_BILLING_BLOCKED");
      var request = session.retainControlledEvaluation(true, null);
      assertThat(request.evidence().permitsCreation()).isTrue();
      byte[] candidate = session.gs.physicalSession();
      String accountBefore = session.capacityImage() + session.capacityDecisionImage();
      String transitionsBefore = session.gsReceiptImage();
      String chargeLookup =
          "SELECT tenant_id, admission_id, mutation_digest, account_denial_id, account_send_state"
              + " FROM game_session_capacity_evidence_charge WHERE admission_attempt_id=?";
      assertThat(session.gs.dsl().fetchOne(chargeLookup, request.admissionAttemptId())).isNull();

      int blocker = lockGameSessionUsage(lock, request.identity().tenantId());
      Instant expiry = request.evidence().expiresAt();
      var lockSql = DSL.using(lock, SQLDialect.POSTGRES);
      java.util.concurrent.Future<?> result;
      try {
        awaitUsageWaitWindow(lockSql, expiry);
        result = worker.submit(() -> session.complete(request));
        requireUsageWaitBeforeExpiry(inspector, blocker, expiry);
        waitForDatabaseTime(lockSql, expiry);
      } finally {
        lock.rollback();
      }
      var uncertain =
          assertThrows(
                  java.util.concurrent.ExecutionException.class,
                  () -> result.get(3, TimeUnit.SECONDS))
              .getCause();
      assertThat(uncertain)
          .isInstanceOf(IllegalStateException.class)
          .isNotInstanceOf(CapacityRefusedException.class);
      assertThat(uncertain.getCause()).isInstanceOf(StatusRuntimeException.class);
      var transportFailure = (StatusRuntimeException) uncertain.getCause();
      // At the shared DEMO cutoff the RPC can expire before Account's refusal reaches the caller.
      // Both outcomes leave the exact Game Session send unresolved, never refunded or accepted.
      if (transportFailure.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED) {
        assertCapacityFailure(transportFailure, Status.Code.UNAVAILABLE, "ENTITLEMENT_UNAVAILABLE");
      }

      var retained = session.gs.dsl().fetchSingle(chargeLookup, request.admissionAttemptId());
      assertThat(retained.get("tenant_id", UUID.class)).isEqualTo(request.identity().tenantId());
      assertThat(retained.get("admission_id", UUID.class))
          .isEqualTo(request.identity().admissionId());
      assertThat(retained.get("mutation_digest", String.class)).isEqualTo(request.mutationDigest());
      assertThat(retained.get("account_denial_id", UUID.class)).isNull();
      assertThat(retained.get("account_send_state", String.class)).isEqualTo("MAY_HAVE_SENT");
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                  .get(0, Long.class))
          .isZero();
      assertThat(session.capacityImage() + session.capacityDecisionImage())
          .isEqualTo(accountBefore);
      assertThat(session.gsReceiptImage()).isEqualTo(transitionsBefore);
      assertThat(session.genesis().tokenHash()).isEqualTo(credential.tokenSha256());
      assertProvisionalUnchanged(session, candidate);
    }
  }

  private static DropFirstCapacityCommitResponse dropExpiredCapacityDenial(
      Session session, TenantCapacityAdmission.Request request) throws Exception {
    assertThat(CLOCK.instant()).isBefore(request.evidence().expiresAt());
    session.gs.claimCapacitySendForControlledRecovery(
        request, Clock.fixed(request.evidence().evaluatedAt(), ZoneOffset.UTC));
    // The creating send claim already committed. Delay delivery of the original request
    // until both owner clocks establish expiry of the same retained evaluation.
    Instant expiry = request.evidence().expiresAt();
    long untilExpiryMillis = Math.max(0, expiry.toEpochMilli() - CLOCK.millis());
    long clockWaitDeadline =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(untilExpiryMillis + 5_000L);
    Instant postgresTime = Instant.MIN;
    var source = session.account.dataSource;
    var pollSource =
        new org.springframework.jdbc.datasource.DriverManagerDataSource(
            source.getUrl(), source.getUsername(), source.getPassword());
    pollSource.setSchema(source.getSchema());
    var connectionProperties = new java.util.Properties();
    if (source.getConnectionProperties() != null) {
      connectionProperties.putAll(source.getConnectionProperties());
    }
    long setupSeconds = TimeUnit.NANOSECONDS.toSeconds(clockWaitDeadline - System.nanoTime());
    assertThat(setupSeconds).as("remaining time to connect for the expiry poll").isPositive();
    String setupTimeout = Long.toString(setupSeconds);
    connectionProperties.setProperty("loginTimeout", setupTimeout);
    connectionProperties.setProperty("connectTimeout", setupTimeout);
    connectionProperties.setProperty("socketTimeout", setupTimeout);
    pollSource.setConnectionProperties(connectionProperties);
    // Each query then uses the remaining part of the same wait budget.
    try (var pollConnection = pollSource.getConnection()) {
      var pollSql = DSL.using(pollConnection, SQLDialect.POSTGRES);
      while (CLOCK.instant().isBefore(expiry) || postgresTime.isBefore(expiry)) {
        long remainingNanos = clockWaitDeadline - System.nanoTime();
        if (remainingNanos <= 0) {
          throw new AssertionError(
              "JVM and PostgreSQL clocks did not both reach capacity evidence expiry"
                  + " (jvmTime="
                  + CLOCK.instant()
                  + ", postgresTime="
                  + postgresTime
                  + ")");
        }
        int queryTimeoutSeconds =
            Math.max(1, (int) Math.ceil((double) remainingNanos / TimeUnit.SECONDS.toNanos(1)));
        pollConnection.setNetworkTimeout(
            Runnable::run, (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        var clockQuery = pollSql.resultQuery("SELECT clock_timestamp()");
        clockQuery.queryTimeout(queryTimeoutSeconds);
        postgresTime =
            Objects.requireNonNull(
                    clockQuery.fetchOne(0, OffsetDateTime.class),
                    "PostgreSQL clock returned no time")
                .toInstant();
        remainingNanos = clockWaitDeadline - System.nanoTime();
        if (remainingNanos <= 0) {
          throw new AssertionError(
              "PostgreSQL clock poll exceeded the shared expiry wait deadline"
                  + " (jvmTime="
                  + CLOCK.instant()
                  + ", postgresTime="
                  + postgresTime
                  + ")");
        }
        if (CLOCK.instant().isBefore(expiry) || postgresTime.isBefore(expiry)) {
          TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(10), remainingNanos));
        }
      }
    }
    assertThat(CLOCK.instant()).isAfterOrEqualTo(expiry);
    assertThat(postgresTime).isAfterOrEqualTo(expiry);
    var fault = new DropFirstCapacityCommitResponse(request, Failure.CAPACITY_EVALUATION_EXPIRED);
    session.startCapacityClient(fault.channels());
    var lost =
        assertThrows(
            StatusRuntimeException.class,
            () -> session.capacityClient.commit(request, CLOCK.millis() + 5_000L));
    assertThat(lost.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(fault.successfullyDropped).isTrue();
    return fault;
  }

  /** Changes one completed, exact authenticated response into plain caller-facing UNAVAILABLE. */
  private static final class DropFirstCapacityCommitResponse implements ClientInterceptor {
    private final TenantCapacityAdmission.Request exact;
    // Null selects the exact successful reservation instead of a typed refusal.
    private final Failure expectedKind;
    private Consumer<CommitTenantCapacityAdmissionResponse> beforeOutcomeDelivery;
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger outcomeReads =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger reservationReads =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicReference<UUID> observedDenial =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<TenantCapacityAdmission.Result>
        observedReservation = new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicBoolean successfullyDropped =
        new java.util.concurrent.atomic.AtomicBoolean();

    DropFirstCapacityCommitResponse(TenantCapacityAdmission.Request exact, Failure expectedKind) {
      this.exact = exact;
      this.expectedKind = expectedKind;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
      var delegate = next.newCall(method, options);
      boolean outcomeRead =
          net.firedevops.firemud.account.v1.AccountServiceGrpc
              .getReadTenantCapacityAdmissionOutcomeMethod()
              .getFullMethodName()
              .equals(method.getFullMethodName());
      boolean reservationRead =
          net.firedevops.firemud.account.v1.AccountServiceGrpc
              .getReadTenantCapacityAdmissionReservationMethod()
              .getFullMethodName()
              .equals(method.getFullMethodName());
      if (outcomeRead || reservationRead) {
        (outcomeRead ? outcomeReads : reservationReads).incrementAndGet();
        // Either retained read can return the original reservation to the recovering caller.
        var beforeDelivery = beforeOutcomeDelivery;
        if (beforeDelivery == null) return delegate;
        return new SimpleForwardingClientCall<ReqT, RespT>(delegate) {
          @Override
          public void start(Listener<RespT> listener, Metadata headers) {
            super.start(
                new SimpleForwardingClientCallListener<RespT>(listener) {
                  @Override
                  public void onMessage(RespT message) {
                    if (message instanceof CommitTenantCapacityAdmissionResponse response) {
                      beforeDelivery.accept(response);
                    }
                    super.onMessage(message);
                  }
                },
                headers);
          }
        };
      }
      if (!net.firedevops.firemud.account.v1.AccountServiceGrpc
              .getCommitTenantCapacityAdmissionMethod()
              .getFullMethodName()
              .equals(method.getFullMethodName())
          || calls.incrementAndGet() != 1) {
        return delegate;
      }
      return new SimpleForwardingClientCall<ReqT, RespT>(delegate) {
        @Override
        public void start(Listener<RespT> listener, Metadata headers) {
          super.start(
              new SimpleForwardingClientCallListener<RespT>(listener) {
                private UUID withheld;
                private TenantCapacityAdmission.Result withheldReservation;

                @Override
                public void onMessage(RespT message) {
                  if (message instanceof CommitTenantCapacityAdmissionResponse response) {
                    var refusal =
                        TenantCapacityAdmissionGrpcCodec.readRefusalDetails(exact, response);
                    if (expectedKind == null && refusal.isEmpty()) {
                      var reservation =
                          TenantCapacityAdmissionGrpcCodec.requireResponse(exact, response);
                      if (reservation.state() == TenantCapacityAdmission.State.RESERVED) {
                        withheldReservation = reservation;
                        return;
                      }
                    }
                    if (refusal.isPresent()
                        && refusal.orElseThrow().code() == expectedKind
                        && refusal.orElseThrow().durableDenialId() != null) {
                      withheld = refusal.orElseThrow().durableDenialId();
                      return;
                    }
                  }
                  super.onMessage(message);
                }

                @Override
                public void onClose(Status status, Metadata trailers) {
                  if (status.isOk() && (withheld != null || withheldReservation != null)) {
                    observedDenial.set(withheld);
                    observedReservation.set(withheldReservation);
                    successfullyDropped.set(true);
                    super.onClose(Status.UNAVAILABLE, new Metadata());
                    return;
                  }
                  super.onClose(status, trailers);
                }
              },
              headers);
        }
      };
    }

    GrpcChannelFactory channels() {
      return new GrpcChannelFactory() {
        @Override
        public ManagedChannel buildChannelWithoutRetries(
            String target,
            int defaultPort,
            CommonGrpcClientProperties properties,
            boolean keepAlive)
            throws javax.net.ssl.SSLException {
          var channel =
              super.buildChannelWithoutRetries(target, defaultPort, properties, keepAlive);
          return withCapacityInterceptor(channel, DropFirstCapacityCommitResponse.this);
        }
      };
    }
  }

  @Test
  void authenticatedQuotaDenialFreesTheLastActiveSlotForADistinctAdmission() throws Exception {
    try (Session session = new Session(CLOCK, 1, 2, true)) {
      session.provisionCapacityRefusalBudget();
      // Keep the lease's current DEMO authority eligible. Control only the retained first
      // capacity evaluation's quota; Account still decides and retains the actual refusal.
      var first = session.retainControlledEvaluation(true, "0");
      assertThat(first.evidence().quota()).isZero();
      assertThat(first.evidence().permitsCreation()).isTrue();
      byte[] firstCandidate = session.gs.physicalSession();
      String firstCapacity = session.capacityImage();
      var denial = assertThrows(CapacityRefusedException.class, () -> session.complete(first));
      UUID denialId = assertExactAccountQuotaDenial(session, first, denial);
      String decisionReadback =
          "SELECT to_jsonb(d)::text FROM account_capacity_origin_decisions d WHERE decision_id=?";
      String retainedDecision =
          session.dsl.fetchSingle(decisionReadback, denialId).get(0, String.class);
      assertThat(session.capacityImage()).isEqualTo(firstCapacity);
      assertThat(
              session
                  .gs
                  .dsl()
                  .fetchSingle("SELECT count(*) FROM game_session_original_new_capacity_execution")
                  .get(0, Long.class))
          .isZero();
      var firstCharge =
          session
              .gs
              .dsl()
              .fetchSingle(
                  "SELECT * FROM game_session_capacity_evidence_charge WHERE"
                      + " admission_attempt_id=?",
                  first.admissionAttemptId());
      assertThat(firstCharge.get("account_denial_id", UUID.class)).isEqualTo(denialId);
      assertProvisionalUnchanged(session, firstCandidate);

      session.stopCapacityServer();
      var replay = assertThrows(CapacityRefusedException.class, () -> session.complete(first));
      assertThat(replay.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
      assertThat(replay.durableDenialId()).isEqualTo(denialId);
      assertThat(session.dsl.fetchSingle(decisionReadback, denialId).get(0, String.class))
          .isEqualTo(retainedDecision);

      session.startCapacityServer();
      var second = session.gs.prepareSecondAdmission();
      assertThatThrownBy(session.gs::prepareSecondAdmission)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Second admission has already been prepared");
      var secondRequest = session.prepareSecondCapacityRequest(second);
      assertThat(secondRequest.evidence().quota())
          .isPositive()
          .isEqualTo(session.capacityRequest.evidence().quota());
      assertThat(secondRequest.identity().tenantId()).isEqualTo(first.identity().tenantId());
      assertThat(secondRequest.identity().requestId()).isNotEqualTo(first.identity().requestId());
      assertThat(secondRequest.identity().admissionId())
          .isNotEqualTo(first.identity().admissionId());
      assertThat(secondRequest.admissionAttemptId()).isNotEqualTo(first.admissionAttemptId());

      var receipt =
          session.gs.complete(
              second,
              session.client,
              session.jwks,
              session.jwt,
              CLOCK.millis() + 10_000L,
              session.capacityClient,
              secondRequest);
      assertThat(receipt.transitionId()).isEqualTo(second.decisionId());
      assertPhysicalSession(second.physicalSession(), receipt);
      assertThat(session.gs.finalReadCalls()).isOne();
      assertProvisionalUnchanged(session, firstCandidate);

      session.stopCapacityServer();
      var replayAfterSlotReuse =
          assertThrows(CapacityRefusedException.class, () -> session.complete(first));
      assertThat(replayAfterSlotReuse.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
      assertThat(replayAfterSlotReuse.durableDenialId()).isEqualTo(denialId);

      var charges =
          session
              .gs
              .dsl()
              .fetch(
                  "SELECT * FROM game_session_capacity_evidence_charge WHERE tenant_id=?",
                  first.identity().tenantId());
      assertThat(charges).hasSize(2).contains(firstCharge);
      var secondCharge =
          charges.stream()
              .filter(charge ->
                  secondRequest
                      .admissionAttemptId()
                      .equals(charge.get("admission_attempt_id", UUID.class)))
              .findFirst()
              .orElseThrow();
      assertThat(secondCharge.get("account_denial_id", UUID.class)).isNull();
      var execution =
          session
              .gs
              .dsl()
              .fetchSingle("SELECT * FROM game_session_original_new_capacity_execution");
      var reservation =
          session.dsl.fetchSingle("SELECT * FROM account_tenant_capacity_reservations");
      assertThat(execution.get("admission_attempt_id", UUID.class))
          .isEqualTo(secondRequest.admissionAttemptId());
      assertThat(execution.get("status", String.class)).isEqualTo("COMMITTED");
      assertThat(reservation.get("admission_attempt_id", UUID.class))
          .isEqualTo(secondRequest.admissionAttemptId());
      assertThat(execution.get("reservation_id", UUID.class))
          .isEqualTo(reservation.get("reservation_id", UUID.class));
      assertThat(session.dsl.fetchSingle(decisionReadback, denialId).get(0, String.class))
          .isEqualTo(retainedDecision);
    }
  }

  private static UUID assertExactAccountQuotaDenial(
      Session session, TenantCapacityAdmission.Request request, CapacityRefusedException denial) {
    assertThat(denial.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
    UUID denialId = denial.durableDenialId();
    assertExactAccountDenial(session, request, denial.code(), denialId);
    return denialId;
  }

  private static void assertExactAccountDenial(
      Session session, TenantCapacityAdmission.Request request, Failure kind, UUID denialId) {
    assertThat(denialId).isNotNull();
    var decision =
        session.dsl.fetchSingle(
            "SELECT * FROM account_capacity_origin_decisions WHERE decision_id=?", denialId);
    assertThat(decision.get("decision", String.class)).isEqualTo("NO_ACCEPT");
    assertThat(decision.get("refusal_code", String.class)).isEqualTo(kind.name());
    assertThat(decision.get("admission_attempt_id", UUID.class))
        .isEqualTo(request.admissionAttemptId());
    assertThat(decision.get("canonical_payload", byte[].class))
        .containsExactly(CapacityAdmissionDigest.preimage(request));
    assertThat(
            session
                .dsl
                .fetchSingle("SELECT count(*) FROM account_tenant_capacity_reservations")
                .get(0, Long.class))
        .isZero();
  }

  @Test
  void exactRetainedEvaluationOutsideOwnerWindowIsStaleWithoutOwnerMutation() throws Exception {
    try (Session session = session()) {
      // An expired creating evaluation instead needs a durable, budgeted NO_ACCEPT receipt.
      var request = session.retainControlledEvaluation(false, null);
      assertThat(request.evidence().permitsCreation()).isFalse();
      waitForDatabaseTime(session.dsl, request.evidence().expiresAt());
      assertCapacityRefusalWithoutMutation(
          session, request, Status.Code.UNAVAILABLE, "CAPACITY_ADMISSION_STALE");
    }
  }

  @Test
  void capacityOwnerAcceptsFreshEvidenceWhenItsApplicationClockTrailsPostgres() throws Exception {
    try (Session session = session()) {
      var evidence = session.capacityRequest.evidence();
      Instant callerNotBefore =
          Instant.ofEpochSecond(
              session.account.committedCandidate.identity().notBeforeEpochSecond());
      Clock behindEvidence = Clock.fixed(evidence.evaluatedAt().minusNanos(1), ZoneOffset.UTC);
      assertThat(behindEvidence.instant())
          .isAfterOrEqualTo(callerNotBefore)
          .isBefore(evidence.evaluatedAt());
      assertThat(AccountTenantCapacityRepository.databaseNow(session.dsl))
          .isAfterOrEqualTo(evidence.evaluatedAt());

      var owner = session.account.capacityOwner(behindEvidence);
      var result = owner.commit(session.capacityRequest, GS);

      assertThat(result.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      var usage =
          session.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage "
                  + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
              result.identity().tenantId());
      assertThat(usage.get("held_units", Long.class)).isEqualTo(1L);
      assertThat(usage.get("used_units", Long.class)).isZero();
    }
  }

  @Test
  void applicationAuthorityCutoffAfterReservationStagingRollsBackWhileDatabaseEvidenceIsFresh()
      throws Exception {
    try (Session session = session()) {
      var request = session.retainControlledEvaluation(true, null);
      var evidence = request.evidence();
      var caller = session.account.committedCandidate.identity();
      Instant stillCurrent = evidence.evaluatedAt().minusNanos(1);
      assertThat(stillCurrent)
          .isAfterOrEqualTo(Instant.ofEpochSecond(caller.notBeforeEpochSecond()))
          .isBefore(evidence.evaluatedAt());
      Instant callerCutoff = Instant.ofEpochSecond(caller.expiresAtEpochSecond());
      assertThat(stillCurrent).isBefore(callerCutoff);
      assertThat(AccountTenantCapacityRepository.databaseNow(session.dsl))
          .isBefore(evidence.expiresAt());
      String before = session.capacityImage() + session.capacityDecisionImage();
      var staged = new java.util.concurrent.atomic.AtomicBoolean();
      Clock appClock = org.mockito.Mockito.mock(Clock.class);
      org.mockito.Mockito.when(appClock.instant())
          .thenAnswer(ignored -> {
            if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive()) return stillCurrent;
            // session.dsl is backed by TransactionAwareDataSourceProxy over the very same data
            // source used by capacityOwner; only the enlisted thread can see the staged row.
            boolean reservationStaged =
                session.dsl.fetchExists(
                    DSL.selectOne()
                        .from(DSL.table("account_tenant_capacity_reservations"))
                        .where(
                            DSL.field("request_id", UUID.class)
                                .eq(request.identity().requestId())));
            if (!reservationStaged) return stillCurrent;
            assertThat(AccountTenantCapacityRepository.databaseNow(session.dsl))
                .isBefore(evidence.expiresAt());
            staged.set(true);
            return callerCutoff;
          });

      assertThatThrownBy(() -> session.account.capacityOwner(appClock).commit(request, GS))
          .isInstanceOfSatisfying(
              AccountTenantCapacityRepository.CapacityException.class,
              failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
      assertThat(staged).isTrue();
      assertThat(session.capacityImage() + session.capacityDecisionImage()).isEqualTo(before);

      var stillEligible = session.account.capacityOwner(Clock.fixed(stillCurrent, ZoneOffset.UTC));
      assertThat(stillEligible.commit(request, GS).state())
          .isEqualTo(TenantCapacityAdmission.State.RESERVED);
    }
  }

  @Test
  void actualUsageLockWaitAcrossExpiryCannotCreateAReservationEvenWithAFrozenOwnerClock()
      throws Exception {
    try (Session session = session();
        var worker = Executors.newSingleThreadExecutor();
        var lock = session.account.dataSource.getConnection();
        var inspector = session.account.dataSource.getConnection()) {
      // Exercise the same owner, transaction, and SQL path on the worker before timing the
      // actual lock wait. Non-creating evidence makes the warm-up refuse without a reservation.
      var warmup = session.retainControlledEvaluation(false, null);
      session.provisionCapacityRefusalBudget();
      var warmupOwner = session.account.capacityOwner(CLOCK);
      assertThatThrownBy(
              () -> worker.submit(() -> warmupOwner.commit(warmup, GS)).get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(AccountTenantCapacityRepository.CapacityException.class)
          .hasStackTraceContaining("TENANT_BILLING_BLOCKED");
      int blocker = lockGameSessionUsage(lock, warmup.identity().tenantId());
      var request = session.retainControlledEvaluation(true, null);
      String before = session.capacityImage();
      var owner =
          session.account.capacityOwner(
              Clock.fixed(request.evidence().evaluatedAt(), ZoneOffset.UTC));
      Instant expiry = request.evidence().expiresAt();
      var lockSql = DSL.using(lock, SQLDialect.POSTGRES);
      java.util.concurrent.Future<?> result;
      try {
        awaitUsageWaitWindow(lockSql, expiry);
        result = worker.submit(() -> owner.commit(request, GS));
        requireUsageWaitBeforeExpiry(inspector, blocker, expiry);
        waitForDatabaseTime(lockSql, expiry);
      } finally {
        lock.rollback();
      }
      assertThatThrownBy(() -> result.get(3, TimeUnit.SECONDS))
          .hasCauseInstanceOf(AccountTenantCapacityRepository.CapacityException.class)
          .hasStackTraceContaining("CAPACITY_EVALUATION_EXPIRED");
      assertThat(session.capacityImage()).isEqualTo(before);
      assertThat(session.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations")))
          .isZero();
    }
  }

  private static int lockGameSessionUsage(java.sql.Connection lock, UUID tenantId)
      throws java.sql.SQLException {
    lock.setAutoCommit(false);
    int blocker;
    try (var statement = lock.createStatement();
        var pid = statement.executeQuery("SELECT pg_backend_pid()")) {
      assertThat(pid.next()).isTrue();
      blocker = pid.getInt(1);
    }
    try (var statement =
        lock.prepareStatement(
            "SELECT * FROM account_tenant_capacity_usage WHERE tenant_uuid = ? "
                + "AND owner_service = 'game-session-service' FOR UPDATE")) {
      statement.setObject(1, tenantId);
      try (var usage = statement.executeQuery()) {
        assertThat(usage.next()).isTrue();
      }
    }
    return blocker;
  }

  private static void requireUsageWaitBeforeExpiry(
      Connection connection, int blocker, Instant expiry)
      throws InterruptedException, SQLException {
    var inspector = DSL.using(connection, SQLDialect.POSTGRES);
    long watchdog = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    for (long remaining = watchdog - System.nanoTime();
        remaining > 0L;
        remaining = watchdog - System.nanoTime()) {
      connection.setNetworkTimeout(
          Runnable::run, (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
      var sample =
          inspector.fetchSingle(
              "SELECT min(waiter.waitstart) FROM pg_locks waiter "
                  + "JOIN pg_stat_activity activity ON activity.pid = waiter.pid "
                  + "WHERE NOT waiter.granted AND ? = ANY(pg_blocking_pids(waiter.pid)) "
                  + "AND activity.query LIKE 'SELECT * FROM account_tenant_capacity_usage%'",
              blocker);
      OffsetDateTime waitStartedAt = sample.get(0, OffsetDateTime.class);
      if (waitStartedAt != null) {
        assertThat(waitStartedAt.toInstant())
            .as("the database recorded the usage lock wait starting before expiry")
            .isBefore(expiry);
        return;
      }
      TimeUnit.NANOSECONDS.sleep(
          Math.min(TimeUnit.MILLISECONDS.toNanos(10), Math.max(0, watchdog - System.nanoTime())));
    }
    throw new AssertionError("The actual owner did not wait on the held usage row before expiry");
  }

  private static void awaitUsageWaitWindow(DSLContext lockSql, Instant expiry) {
    // Give the worker four seconds to reach the physical lock, with one second of the
    // five-second owner budget left for the refusal path after the row is released.
    assertThat(waitForDatabaseTime(lockSql, expiry.minusSeconds(4)))
        .as("database time before submitting the owner")
        .isBefore(expiry);
  }

  private static Instant waitForDatabaseTime(DSLContext dsl, Instant target) {
    var observed =
        dsl.fetchSingle(
                "WITH wake AS MATERIALIZED (SELECT pg_sleep(GREATEST(0,"
                    + " extract(epoch FROM (?::timestamptz - clock_timestamp())))))"
                    + " SELECT clock_timestamp() FROM wake",
                AccountTenantCapacityRepository.at(target))
            .get(0, OffsetDateTime.class)
            .toInstant();
    assertThat(observed).isAfterOrEqualTo(target.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    return observed;
  }

  private static void assertCapacityRefusalWithoutMutation(
      Session session, TenantCapacityAdmission.Request request, Status.Code status, String code)
      throws Exception {
    byte[] candidate = session.gs.physicalSession();
    assertThat(candidate).isNotNull();
    String before = session.capacityImage() + session.durableImage();
    String beforeDecision = session.capacityDecisionImage();
    assertCapacityFailure(
        assertThrows(
            StatusRuntimeException.class,
            () -> session.capacityClient.commit(request, CLOCK.millis() + 5_000L)),
        status,
        code);
    assertThat(session.capacityImage() + session.durableImage()).isEqualTo(before);
    assertThat(session.capacityDecisionImage()).isEqualTo(beforeDecision);
    assertProvisionalUnchanged(session, candidate);
  }

  @Test
  void retainedOriginalReplaysBeforeChangedNonCreatingEvidenceCanBecomeADenial() throws Exception {
    try (Session session = session()) {
      String unretainedScopeHash =
          RuntimePlayerAdmissionEntitlementEvidence.connectScopeTokenHash("unretained-test-scope");
      var wrongScope =
          session.retainControlledEvaluation(true, null, Map.of(), unretainedScopeHash);
      assertCapacityRefusalWithoutMutation(
          session, wrongScope, Status.Code.UNAVAILABLE, "ENTITLEMENT_UNAVAILABLE");
      var first = session.capacityClient.commit(session.capacityRequest, CLOCK.millis() + 5_000L);
      var changed = session.retainControlledEvaluation(false, null);
      var quotaRefusal = session.retainControlledEvaluation(true, "0");
      byte[] candidate = session.gs.physicalSession();
      assertThat(candidate).isNotNull();
      String before = session.capacityImage() + session.durableImage();
      String retainedDecision = session.capacityDecisionImage();
      StatusRuntimeException failure =
          assertThrows(
              StatusRuntimeException.class,
              () -> session.capacityClient.commit(changed, CLOCK.millis() + 5_000L));
      assertCapacityFailure(failure, Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT");
      assertCapacityRefusalWithoutMutation(
          session, wrongScope, Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT");
      assertCapacityRefusalWithoutMutation(
          session, quotaRefusal, Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT");
      var player = (TenantCapacityAdmission.PlayerContext) session.capacityRequest.context();
      try (var replayCaller = Executors.newVirtualThreadPerTaskExecutor()) {
        session.serializable.executeWithoutResult(status -> {
          assertThat(
                  session.dsl.fetchOne(
                      "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE",
                      player.accountId()))
              .isNotNull();
          assertThat(
                  CompletableFuture.supplyAsync(
                          () ->
                              session.capacityClient.commit(
                                  session.capacityRequest, CLOCK.millis() + 5_000L),
                          replayCaller)
                      .orTimeout(6L, TimeUnit.SECONDS)
                      .join())
              .isEqualTo(first);
        });
      }
      assertThat(session.capacityImage() + session.durableImage()).isEqualTo(before);
      assertThat(session.capacityDecisionImage()).isEqualTo(retainedDecision);
      assertProvisionalUnchanged(session, candidate);
    }
  }

  private static void assertProvisionalUnchanged(Session session, byte[] candidate) {
    assertThat(session.gs.physicalSession()).containsExactly(candidate);
    assertThat(
            session
                .gs
                .dsl()
                .fetchSingle(
                    "SELECT status FROM game_session_canonical_binding_transition WHERE"
                        + " transition_id = ?",
                    session.gs.decisionId())
                .get(0, String.class))
        .isEqualTo("PROVISIONAL");
  }

  private static java.util.Map<String, String> withoutLeaseValues(
      java.util.Map<String, String> image) {
    var result = new java.util.TreeMap<>(image);
    result.keySet().removeIf(key -> key.startsWith("redis:tick-executor-lease:"));
    return result;
  }

  private static java.util.List<Long> regionFenceImage(Session session) {
    return session
        .gs
        .dsl()
        .fetch(
            "SELECT executor_fence FROM game_session_region_runtime_status"
                + " ORDER BY tenant_id, game_instance_id, region_id")
        .getValues("executor_fence", Long.class);
  }

  private static void assertCapacityFailure(
      StatusRuntimeException failure, Status.Code expectedStatus, String expectedCode)
      throws Exception {
    assertThat(failure.getStatus().getCode()).isEqualTo(expectedStatus);
    var status = Objects.requireNonNull(StatusProto.fromThrowable(failure));
    assertThat(status.getDetailsCount()).isOne();
    assertThat(status.getDetails(0).unpack(ErrorDetail.class).getCode()).isEqualTo(expectedCode);
  }

  private Session session() throws Exception {
    return session(CLOCK);
  }

  private Session session(Clock capacityClock) throws Exception {
    return session(capacityClock, 128, 128);
  }

  private Session session(Clock capacityClock, int maximumActiveRecords, int maximumRetainedRecords)
      throws Exception {
    accountFixtures.temporaryDirectory = temporaryDirectory;
    return new Session(capacityClock, maximumActiveRecords, maximumRetainedRecords);
  }

  private static ManagedChannel withCapacityInterceptor(
      ManagedChannel channel, ClientInterceptor interceptor) {
    Channel intercepted = ClientInterceptors.intercept(channel, interceptor);
    return new ManagedChannel() {
      @Override
      public ManagedChannel shutdown() {
        channel.shutdown();
        return this;
      }

      @Override
      public ManagedChannel shutdownNow() {
        channel.shutdownNow();
        return this;
      }

      @Override
      public boolean isShutdown() {
        return channel.isShutdown();
      }

      @Override
      public boolean isTerminated() {
        return channel.isTerminated();
      }

      @Override
      public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return channel.awaitTermination(timeout, unit);
      }

      @Override
      public String authority() {
        return intercepted.authority();
      }

      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions options) {
        return intercepted.newCall(method, options);
      }
    };
  }

  private static final class CapacityCommitCountingChannelFactory extends GrpcChannelFactory {
    private final GrpcChannelFactory delegateFactory;
    private final AtomicInteger commitCalls;
    private final AtomicInteger outcomeCalls;
    private final AtomicInteger reservationCalls;

    CapacityCommitCountingChannelFactory(
        GrpcChannelFactory delegateFactory,
        AtomicInteger commitCalls,
        AtomicInteger outcomeCalls,
        AtomicInteger reservationCalls) {
      this.delegateFactory = Objects.requireNonNull(delegateFactory);
      this.commitCalls = Objects.requireNonNull(commitCalls);
      this.outcomeCalls = Objects.requireNonNull(outcomeCalls);
      this.reservationCalls = Objects.requireNonNull(reservationCalls);
    }

    @Override
    public ManagedChannel buildChannelWithoutRetries(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws javax.net.ssl.SSLException {
      ManagedChannel channel =
          delegateFactory.buildChannelWithoutRetries(target, defaultPort, properties, keepAlive);
      return withCapacityInterceptor(
          channel,
          new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
              if (net.firedevops.firemud.account.v1.AccountServiceGrpc
                  .getCommitTenantCapacityAdmissionMethod()
                  .getFullMethodName()
                  .equals(method.getFullMethodName())) {
                commitCalls.incrementAndGet();
              }
              if (net.firedevops.firemud.account.v1.AccountServiceGrpc
                  .getReadTenantCapacityAdmissionOutcomeMethod()
                  .getFullMethodName()
                  .equals(method.getFullMethodName())) {
                outcomeCalls.incrementAndGet();
              }
              if (net.firedevops.firemud.account.v1.AccountServiceGrpc
                  .getReadTenantCapacityAdmissionReservationMethod()
                  .getFullMethodName()
                  .equals(method.getFullMethodName())) {
                reservationCalls.incrementAndGet();
              }
              return next.newCall(method, options);
            }
          });
    }
  }

  /** Records each Account confirmation request the Game Session lease client sends. */
  private static final class ConfirmationCapturingChannelFactory extends GrpcChannelFactory {
    private final java.util.List<
            net.firedevops.firemud.account.v1.ConfirmOriginalNewGameplayAdmissionRequest>
        confirmations;

    ConfirmationCapturingChannelFactory(
        java.util.List<net.firedevops.firemud.account.v1.ConfirmOriginalNewGameplayAdmissionRequest>
            confirmations) {
      this.confirmations = Objects.requireNonNull(confirmations);
    }

    @Override
    public ManagedChannel buildChannel(
        String target,
        int defaultPort,
        CommonGrpcClientProperties properties,
        boolean keepAlive,
        net.firedevops.firemud.common.grpc.ResolvedGrpcTlsMaterial tlsMaterial)
        throws javax.net.ssl.SSLException {
      return capturing(super.buildChannel(target, defaultPort, properties, keepAlive, tlsMaterial));
    }

    @Override
    public ManagedChannel buildChannelWithoutRetries(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws javax.net.ssl.SSLException {
      return capturing(
          super.buildChannelWithoutRetries(target, defaultPort, properties, keepAlive));
    }

    private ManagedChannel capturing(ManagedChannel channel) {
      return withCapacityInterceptor(
          channel,
          new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
              return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<>(
                  next.newCall(method, options)) {
                @Override
                public void sendMessage(ReqT message) {
                  if (message
                      instanceof
                      net.firedevops.firemud.account.v1.ConfirmOriginalNewGameplayAdmissionRequest
                          confirmation) {
                    confirmations.add(confirmation);
                  }
                  super.sendMessage(message);
                }
              };
            }
          });
    }
  }

  private final class Session implements AutoCloseable {
    private final AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest.PhysicalRedisFixture
        redis =
            AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest.PhysicalRedisFixture
                .start();
    private AccountPostgresIntegrationFixture.OwnedDatabase database;
    private AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest.Fixture account;
    private CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture gs;
    private CanonicalGameplayAdmissionDecisionReadClient reverse;
    private AccountOriginalNewFinalAdmissionGrpcReadClient finalRead;
    private AccountGameplayAdmissionLeaseClient client;
    private final java.util.List<
            net.firedevops.firemud.account.v1.ConfirmOriginalNewGameplayAdmissionRequest>
        confirmations = new java.util.concurrent.CopyOnWriteArrayList<>();
    private AccountTenantCapacityClient capacityClient;
    private final AtomicInteger capacityCommitRpcCalls = new AtomicInteger();
    private final AtomicInteger capacityOutcomeRpcCalls = new AtomicInteger();
    private final AtomicInteger capacityReservationRpcCalls = new AtomicInteger();
    private net.firedevops.firemud.accountservice.client
            .AccountOriginalNewCapacityExecutionReadClient
        capacityRead;
    private final int originRefusalBudget;
    private net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner capacityOwner;
    private net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
        capacityRequest;
    private Server capacityServer;
    private AccountGameplayDelegationTokenRegistry registry;
    private AccountResponseEnvelopeCryptography responseCrypto;
    private DSLContext dsl;
    private TransactionTemplate serializable;
    private Server accountServer;
    private Path pkiDirectory;
    private AccountPublicJwksCache jwks;
    private String jwt;
    private AccountGameplayAdmissionLeaseEvidence lease;
    private CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector targetSelector;

    private void enableOriginReceiving() throws Exception {
      provisionOriginRefusalBudget(originRefusalBudget);
      gs.enableOriginReceiving();
    }

    private void provisionOriginRefusalBudget(int maximumActiveRecords) {
      serializable.executeWithoutResult(status ->
          new AccountCapacityRefusalBudgetRepository(dsl)
              .provision(capacityRequest.identity().tenantId(), maximumActiveRecords));
    }

    private Permit beginOriginObservation(Clock clock) throws Exception {
      return beginOriginObservation(capacityRequest, clock);
    }

    private Permit beginOriginObservation(Clock clock, Duration observationWindow)
        throws Exception {
      return beginOriginObservation(capacityRequest, clock, observationWindow);
    }

    private TenantCapacityAdmission.Request prepareReceivingOriginWithRetainedQuotaDenial() {
      var request = retainControlledEvaluation(true, "0");
      gs.prepareReceivingOrigin(request);
      var refusal =
          assertThrows(
              CapacityRefusedException.class,
              () -> capacityClient.commit(request, CLOCK.millis() + 5_000L));
      assertExactAccountQuotaDenial(this, request, refusal);
      return request;
    }

    private Permit beginOriginObservation(TenantCapacityAdmission.Request request, Clock clock)
        throws Exception {
      return beginOriginObservation(request, clock, Duration.ofSeconds(5));
    }

    private Permit beginOriginObservation(
        TenantCapacityAdmission.Request request, Clock clock, Duration observationWindow)
        throws Exception {
      var receiver = gs.originReceiver(clock);
      return OriginReceivingMtlsTestBridge.call(
          pki.keyManagerFactory(identity("gs")),
          pki.trustManagerFactory(),
          pki.keyManagerFactory(identity("account-client")),
          net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(request),
          headers ->
              receiver.beginObservation(request, clock.instant().plus(observationWindow), headers));
    }

    private void deliverOriginResolution(
        net.firedevops.firemud.common.account.capacity.AccountCapacityOriginResolution resolution,
        Permit permit,
        Clock clock)
        throws Exception {
      var receiver = gs.originReceiver(clock);
      OriginReceivingMtlsTestBridge.call(
          pki.keyManagerFactory(identity("gs")),
          pki.trustManagerFactory(),
          pki.keyManagerFactory(identity("account-client")),
          resolution.canonicalBytes(),
          headers -> {
            receiver.receiveExact(resolution, permit, headers);
            return null;
          });
    }

    private Session(Clock capacityClock, int maximumActiveRecords, int maximumRetainedRecords)
        throws Exception {
      this(capacityClock, maximumActiveRecords, maximumRetainedRecords, false);
    }

    private Session(
        Clock capacityClock,
        int maximumActiveRecords,
        int maximumRetainedRecords,
        boolean allowSecondAdmission)
        throws Exception {
      originRefusalBudget = maximumActiveRecords == 1 ? 1 : 128;
      try {
        database = AccountPostgresIntegrationFixture.checkoutForkCurrentDatabase();
        accountFixtures.temporaryDirectory = temporaryDirectory;
        account =
            accountFixtures.newCapacityPlayerEntitlementFixture(
                redis.client(),
                database.dataSource(ACCOUNT_SCHEMA),
                ACCOUNT_SCHEMA,
                canonicalRoleBirth);
        dsl =
            DSL.using(new TransactionAwareDataSourceProxy(account.dataSource), SQLDialect.POSTGRES);
        var manager = new DataSourceTransactionManager(account.dataSource);
        serializable = new TransactionTemplate(manager);
        serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var generations = new AccountAuthorityGenerationRepository(dsl);
        var outbox = new AccountAuthorityOutboxRepository(dsl);
        var source = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
        var bundles = new AccountAuthEvidenceBundleRepository(dsl, generations, outbox);
        registry =
            new AccountGameplayDelegationTokenRegistry(
                new AccountGameplayDelegationIssuanceRepository(dsl, source, bundles),
                manager,
                redis.client(),
                CLOCK,
                GameSessionAccountDelegationProfile.MAX_REGISTRY_RECORD_BYTES,
                30_000L);
        responseCrypto =
            responseCryptography(
                temporaryDirectory.resolve("actual-final-key-" + UUID.randomUUID()));
        var identity = account.committedCandidate.identity();
        var recovered =
            account.responseRecoveryOwner.recoverInitialLoginResponse(
                identity.requestId(),
                identity.accountId(),
                new CallerIdentity(identity.callerWorkload(), identity.callerContextId()));
        var initial = InitialGameplayLoginResult.fromRecoveredCredential(recovered);
        byte[] token = initial.compactJwtBytes();
        try {
          jwt = new String(token, StandardCharsets.US_ASCII);
        } finally {
          Arrays.fill(token, (byte) 0);
        }
        var trusted = account.signerFixture.trustedJwksSource();
        jwks =
            new AccountPublicJwksCache(
                trusted, trusted.sourceIdentity(), CLOCK, Duration.ofSeconds(30));
        var request =
            AuthenticateRequest.newBuilder()
                .setRequestId(initial.requestId().toString())
                .setEmail("controlled-initial-delivery@example.test")
                .setPassword("controlled-input")
                .setSourceContext(
                    GameplayLoginSourceContext.newBuilder()
                        .setCallerContextId(initial.callerContextId().toString())
                        .setCanonicalClientAddress("203.0.113.10")
                        .setTransportClass(
                            GameplayLoginTransportClass
                                .GAMEPLAY_LOGIN_TRANSPORT_CLASS_TRUSTED_TCP_PROXY))
                .build();
        // Controlled initial delivery only: all response fields derive from real recovered owner
        // bytes. GS independently verifies signature and the complete aggregate before journaling.
        try (var validated =
            CanonicalGameplayLoginResult.fromAuthenticatedResponse(
                projectRecoveredInitial(initial),
                request,
                new AccountAsymmetricJwtVerifier(jwks, CLOCK),
                CLOCK)) {
          gs =
              CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.open(
                  account.dataSource,
                  AccountGameplayAdmissionCurrentSourcesPostgresIntegrationTest.admissionCandidate(
                      account, allowSecondAdmission ? BigInteger.TWO : BigInteger.ONE),
                  validated,
                  Files.createDirectory(
                      temporaryDirectory.resolve("actual-final-sources-" + UUID.randomUUID())),
                  namespace);
        }
        pkiDirectory =
            Files.createDirectory(
                temporaryDirectory.resolve("actual-final-pki-" + UUID.randomUUID()));
        UUID requestId = UUID.randomUUID();
        var gsServer =
            gs.startServer(
                pki.keyManagerFactory(identity("gs")), pki.trustManagerFactory(), requestId);
        var endpoints = new ServiceEndpointsProperties();
        endpoints.setGameSessionService("localhost:" + gsServer.getPort());
        var accountTls = pki.clientProperties(pkiDirectory, identity("account-client"));
        reverse =
            new CanonicalGameplayAdmissionDecisionReadClient(
                endpoints, accountTls, new GrpcChannelFactory(), namespace);
        reverse.init();
        finalRead =
            new AccountOriginalNewFinalAdmissionGrpcReadClient(
                endpoints, accountTls, new GrpcChannelFactory(), namespace);
        finalRead.init();
        restartAccount();
        capacityOwner = account.capacityOwner(capacityClock);
        startCapacityServer();
        // All containers, keys, source servers, and INITIAL setup precede the <=15-second lease.
        lease =
            client
                .acquire(requestId, jwt, gs.candidate(), gs.target(), gs.generation())
                .originalLeaseEvidence();
        gs.installActualCandidate(lease, maximumActiveRecords, maximumRetainedRecords);
        // Finalize within the short lease; the slower capacity evaluation follows.
        finalizeLease(lease, gs.decisionId());
        var scope = account.capacityScope(gs.target());
        targetSelector = targetSelector(requestId, scope);
        capacityRequest = evaluateCapacity(scope, targetSelector, gs.candidate(), gs.decisionId());
        capacityRead =
            new net.firedevops.firemud.accountservice.client
                .AccountOriginalNewCapacityExecutionReadClient(
                endpoints, accountTls, new GrpcChannelFactory(), namespace, CLOCK);
        capacityRead.init();
      } catch (Exception | Error failure) {
        try {
          close();
        } catch (Exception cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    private void startCapacityServer() throws Exception {
      capacityServer =
          new net.firedevops.firemud.accountservice.service.impl.AccountTenantCapacityGrpcService(
                  capacityOwner, namespace)
              .createUnregisteredServer(
                  "127.0.0.1:0",
                  pki.keyManagerFactory(identity("account")),
                  pki.trustManagerFactory());
      capacityServer.start();
      startCapacityClient(new GrpcChannelFactory());
    }

    /** The production composition, whose FINAL read needs the already started reverse server. */
    private void restartCapacityServerWithRetirement() throws Exception {
      restartCapacityServerWithRetirement(CLOCK);
    }

    private void restartCapacityServerWithRetirement(Clock recoveryClock) throws Exception {
      stopCapacityServer();
      var recovery =
          new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
              capacityOwner, dsl, capacityRead, recoveryClock);
      capacityServer =
          new net.firedevops.firemud.accountservice.service.impl.AccountTenantCapacityGrpcService(
                  capacityOwner,
                  new net.firedevops.firemud.accountservice.security
                      .AccountTenantCapacityWorkloadGuard(namespace),
                  new net.firedevops.firemud.accountservice.service
                      .AccountFinalizedCapacityRetirementOwner(
                      capacityOwner, recovery, capacityRead, CLOCK))
              .createUnregisteredServer(
                  "127.0.0.1:0",
                  pki.keyManagerFactory(identity("account")),
                  pki.trustManagerFactory());
      capacityServer.start();
      startCapacityClient(new GrpcChannelFactory());
    }

    private java.util.List<Long> capacityUnits() {
      var usage =
          dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid ="
                  + " ? AND owner_service = 'game-session-service'",
              capacityRequest.identity().tenantId());
      return java.util.List.of(
          usage.get("held_units", Long.class), usage.get("used_units", Long.class));
    }

    private net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownOwner
            .ReceiptDelivery
        accountRetirement() {
      return receipt ->
          capacityClient.retireFinalized(
              receipt,
              net.firedevops.firemud.gamesession.OperationDeadline.start(
                  CLOCK, CLOCK.millis() + 10_000L));
    }

    private void completeObserving(java.util.function.Consumer<String> steps) {
      gs.completeObserving(
          steps,
          client,
          jwks,
          jwt,
          System.currentTimeMillis() + 10_000L,
          capacityClient,
          capacityRequest);
    }

    /** The owners compare the lease with PostgreSQL's clock, so the test waits on that clock. */
    private void awaitLeaseExpiry(AccountGameplayAdmissionLeaseEvidence original) throws Exception {
      awaitDatabase(
          "SELECT extract(epoch FROM clock_timestamp()) * 1000 > ?",
          Long.parseLong((String) original.carrier().get("expiresAt")));
    }

    private void awaitPreparationExpiry(UUID transitionId) throws Exception {
      awaitDatabase(
          "SELECT created_at + INTERVAL '30 seconds' < clock_timestamp()"
              + " FROM game_session_canonical_binding_transition WHERE transition_id = ?",
          transitionId);
    }

    private void awaitDatabase(String condition, Object value) throws Exception {
      long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
      while (!Boolean.TRUE.equals(gs.dsl().fetchValue(condition, value))) {
        if (System.nanoTime() > limit) throw new IllegalStateException("Expiry was not reached");
        gs.renewRegion();
        TimeUnit.MILLISECONDS.sleep(500);
      }
    }

    private void awaitReservationExpiry() throws Exception {
      Object expiry =
          dsl.fetchValue("SELECT max(expires_at) FROM account_tenant_capacity_reservations");
      awaitDatabase("SELECT clock_timestamp() > ?::timestamptz", expiry);
    }

    private int expirySettlements() {
      return dsl.fetchCount(DSL.table("account_gameplay_admission_expiry_settlements"));
    }

    private String leaseState(UUID requestId) {
      return dsl.fetchSingle(
              "SELECT status FROM account_gameplay_admission_lease_operations WHERE request_id = ?",
              requestId)
          .get(0, String.class);
    }

    /** Well formed and otherwise the original, but with another expiry. */
    private AccountGameplayAdmissionLeaseEvidence alteredLease() {
      String expiry = (String) lease.carrier().get("expiresAt");
      return AccountGameplayAdmissionLeaseEvidence.parseCanonical(
          lease
              .canonicalJson()
              .replace(
                  "\"expiresAt\":\"" + expiry + "\"",
                  "\"expiresAt\":\"" + (Long.parseLong(expiry) - 1) + "\""));
    }

    private String transitionStatus() {
      return status("game_session_canonical_binding_transition");
    }

    private String executionStatus() {
      return status("game_session_original_new_capacity_execution");
    }

    private String status(String table) {
      return gs.dsl()
          .fetchSingle("SELECT status FROM " + table + " WHERE transition_id = ?", gs.decisionId())
          .get(0, String.class);
    }

    private String teardownState(UUID transitionId) {
      return gs.dsl()
          .fetchSingle(
              "SELECT state FROM game_session_original_new_admitted_teardown WHERE transition_id ="
                  + " ?",
              transitionId)
          .get(0, String.class);
    }

    private void startCapacityClient(GrpcChannelFactory channels) throws Exception {
      if (capacityClient != null) capacityClient.close();
      var capacityEndpoints = new ServiceEndpointsProperties();
      capacityEndpoints.setAccountService("localhost:" + capacityServer.getPort());
      capacityClient =
          new AccountTenantCapacityClient(
              capacityEndpoints,
              pki.clientProperties(pkiDirectory, identity("gs-client")),
              new CapacityCommitCountingChannelFactory(
                  channels,
                  capacityCommitRpcCalls,
                  capacityOutcomeRpcCalls,
                  capacityReservationRpcCalls),
              namespace,
              CLOCK);
      capacityClient.init();
    }

    private CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector targetSelector(
        UUID requestId, CanonicalJoinScopeV2 scope) {
      return new CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector(
          requestId,
          scope.accountId(),
          namespace,
          scope.tenantId(),
          scope.tenantSlug(),
          scope.worldSlug(),
          scope.realmId(),
          scope.realmSlug(),
          scope.playableStateNamespaceId(),
          "SHARED",
          scope.gameInstanceId(),
          scope.catalogRevision(),
          scope.pointerVersion());
    }

    private TenantCapacityAdmission.Request evaluateCapacity(
        CanonicalJoinScopeV2 scope,
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector selector,
        Candidate candidate,
        UUID decisionId) {
      var evidence =
          account
              .playerEntitlementOwner(reverse)
              .evaluate(
                  new net.firedevops.firemud.accountservice.service
                      .AccountPlayerAdmissionEntitlementOwner.Request(
                      selector, scope.connectScopeId(), caller()),
                  jwt);
      return new TenantCapacityAdmission.Request(
              new TenantCapacityAdmission.Identity(
                  scope.tenantId(), selector.readRequestId(), decisionId),
              UUID.randomUUID(),
              1,
              namespace,
              new TenantCapacityAdmission.PlayerContext(
                  scope.accountId(),
                  scope.tenantId(),
                  scope.playableStateNamespaceId(),
                  scope.gameInstanceId(),
                  candidate.characterId(),
                  candidate.sessionId(),
                  scope.realmId(),
                  selector.readRequestId(),
                  "SHARED"),
              TenantCapacityAdmission.Operation.CAPACITY_CREATING,
              new TenantCapacityAdmission.Shape(0, 0, 0),
              new TenantCapacityAdmission.Shape(1, 0, 0),
              TenantCapacityAdmission.Evidence.player(evidence),
              1L,
              null)
          .withDigest();
    }

    private TenantCapacityAdmission.Request prepareSecondCapacityRequest(
        CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.SecondAdmission second) {
      var secondLease =
          client
              .acquire(
                  second.requestId(), jwt, second.candidate(), gs.target(), second.generation())
              .originalLeaseEvidence();
      second.install(secondLease);
      finalizeLease(secondLease, second.decisionId());
      var scope = account.capacityScope(gs.target());
      return evaluateCapacity(
          scope,
          targetSelector(second.requestId(), scope),
          second.candidate(),
          second.decisionId());
    }

    private void finalizeLease(
        AccountGameplayAdmissionLeaseEvidence originalLease, UUID decisionId) {
      var finalized =
          client.finalizeLease(
              jwt, originalLease.canonicalJson().getBytes(StandardCharsets.UTF_8), decisionId);
      assertThat(finalized.state())
          .isEqualTo(
              net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec
                  .State.COMMITTED);
      assertThat(finalized.originalLeaseEvidence().canonicalJson())
          .isEqualTo(originalLease.canonicalJson());
    }

    private void restartAccount() throws Exception {
      restartAccount(CLOCK);
    }

    private void restartAccount(Clock credentialClock) throws Exception {
      if (client != null) client.close();
      if (accountServer != null) {
        accountServer.shutdownNow();
        if (!accountServer.awaitTermination(5, TimeUnit.SECONDS))
          throw new IllegalStateException("Account teardown timed out");
      }
      var verifier =
          new AccountGameplayAdmissionCallerVerifier(
              account.signerFixture.trustedJwksSource(), account.committedIssuanceOwner, CLOCK);
      var leaseOwner =
          new AccountGameplayAdmissionLeaseOwner(verifier, reverse, namespace, account.dataSource);
      var credentialOwner =
          new AccountOriginalNewBoundGameplayCredentialOwner(
              account.dataSource,
              namespace,
              verifier,
              account.signerFixture.signer(),
              registry,
              responseCrypto,
              credentialClock,
              finalRead);
      accountServer =
          AccountGameplayAdmissionLeaseManualFactory.createUnregisteredServer(
              "127.0.0.1:0",
              pki.keyManagerFactory(identity("account")),
              pki.trustManagerFactory(),
              leaseOwner,
              credentialOwner,
              namespace);
      accountServer.start();
      client = leaseClient("gs-client");
    }

    private AccountGameplayAdmissionLeaseClient leaseClient(String identity) throws Exception {
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setAccountService("localhost:" + accountServer.getPort());
      var created =
          new AccountGameplayAdmissionLeaseClient(
              endpoints,
              pki.clientProperties(pkiDirectory, identity(identity)),
              new ConfirmationCapturingChannelFactory(confirmations),
              namespace);
      created.init();
      return created;
    }

    /** Durable revocation of the admitted lineage by its actual Account fence owner. */
    private void revokeLineage() {
      Genesis genesis = genesis();
      var identity =
          new TokenIdentity(
              genesis.accountId(),
              genesis.lineageId(),
              genesis.requestId(),
              genesis.tokenHash(),
              genesis.tokenJti(),
              genesis.notBeforeEpochSecond(),
              genesis.tokenGeneration(),
              genesis.issuanceFence(),
              SourceKind.ORIGINAL_NEW);
      UUID revocationId = UUID.randomUUID();
      serializable.executeWithoutResult(status ->
          new AccountGameplayTokenIdentityFenceRepository(dsl)
              .beginRevocationIntent(
                  identity,
                  revocationId,
                  AccountGameplayTokenIdentityFenceRepository.revocationDigest(
                      identity, revocationId)));
    }

    private byte[] leaseBytes() {
      return lease.canonicalJson().getBytes(StandardCharsets.UTF_8);
    }

    private OriginalNewCredential issue() {
      return client.issueOriginalNewBoundGameplayCredential(jwt, leaseBytes());
    }

    private CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.Receipt complete() {
      return complete(capacityRequest);
    }

    private CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.Receipt complete(
        TenantCapacityAdmission.Request request) {
      return gs.complete(
          client, jwks, jwt, System.currentTimeMillis() + 10_000L, capacityClient, request);
    }

    private void provisionCapacityRefusalBudget() {
      serializable.executeWithoutResult(status -> {
        var budgets = new AccountCapacityRefusalBudgetRepository(dsl);
        budgets.provision(capacityRequest.identity().tenantId(), 1);
        assertThat(budgets.requireReady(capacityRequest.identity().tenantId(), 1, 1)).isEqualTo(1);
      });
    }

    private void stopCapacityServer() throws InterruptedException {
      if (capacityServer != null) {
        capacityServer.shutdownNow();
        if (!capacityServer.awaitTermination(5, TimeUnit.SECONDS))
          throw new IllegalStateException("Capacity server teardown timed out");
        capacityServer = null;
      }
    }

    private Genesis genesis() {
      return serializable.execute(status ->
          new AccountOriginalNewBoundGameplayIssuanceRepository(dsl)
              .readByLease(UUID.fromString((String) lease.carrier().get("leaseId"))));
    }

    /** Controlled evaluation inputs with actual immutable retention. */
    private TenantCapacityAdmission.Request retainControlledEvaluation(
        boolean creationAllowed, @org.jspecify.annotations.Nullable String quota) {
      return retainControlledEvaluation(creationAllowed, quota, Map.of(), null);
    }

    @SuppressWarnings("unchecked")
    private TenantCapacityAdmission.Request retainControlledEvaluation(
        boolean creationAllowed,
        @org.jspecify.annotations.Nullable String quota,
        Map<String, String> targetChanges,
        @org.jspecify.annotations.Nullable String scopeTokenHash) {
      var original = capacityRequest;
      var parsed =
          RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(
              original.evidence().canonicalBytes());
      var fields = parsed.fields();
      Map<String, Object> facts = new LinkedHashMap<>();
      for (String name :
          List.of(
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
        facts.put(name, fields.get(name));
      }
      facts.put("allowNewGameplayBindings", creationAllowed);
      if (quota != null) {
        var quotas = new LinkedHashMap<>((Map<String, Object>) facts.get("quotas"));
        quotas.put(original.context().owner().quota(), quota);
        facts.put("quotas", quotas);
      }
      var target = new LinkedHashMap<>((Map<String, Object>) fields.get("target"));
      target.putAll(targetChanges);
      var evaluation =
          RuntimePlayerAdmissionEntitlementEvidence.fromOwnerEvaluation(
              original.identity().requestId(),
              original.evidence().callerWorkload(),
              scopeTokenHash == null ? parsed.verifiedConnectScopeTokenHash() : scopeTokenHash,
              parsed.membershipSource(),
              target,
              facts,
              (Map<String, Object>) fields.get("sourceReferences"),
              // Account judges the evaluation lifetime on PostgreSQL time alone.
              dsl.fetchSingle("SELECT clock_timestamp()")
                  .get(0, java.time.OffsetDateTime.class)
                  .toInstant());
      serializable.executeWithoutResult(ignored ->
          new AccountTenantCapacityRepository(dsl).retainPlayerEvaluation(evaluation, null));
      return new TenantCapacityAdmission.Request(
              original.identity(),
              original.admissionAttemptId(),
              original.capacityRearmFence(),
              original.targetNamespace(),
              original.context(),
              original.operation(),
              original.priorShape(),
              original.requestedShape(),
              TenantCapacityAdmission.Evidence.player(evaluation),
              original.capacityDelta(),
              null)
          .withDigest();
    }

    private String capacityImage() {
      StringBuilder image = new StringBuilder();
      for (String table :
          List.of(
              "account_tenant_capacity_evaluations",
              "account_tenant_capacity_usage",
              "account_tenant_capacity_reservations",
              "account_tenant_capacity_attempt_history",
              "account_tenant_capacity_recovery_evidence")) {
        image
            .append(table)
            .append(
                dsl.fetch(
                        "SELECT (to_jsonb(t) || jsonb_build_object('_original_xmin',"
                            + " t.xmin::text))::text AS image FROM "
                            + table
                            + " t ORDER BY 1")
                    .getValues("image", String.class));
      }
      return image.toString();
    }

    private String capacityDecisionImage() {
      return dsl.fetch(
              "SELECT (to_jsonb(t) || jsonb_build_object('_xmin', t.xmin::text))::text AS image"
                  + " FROM account_capacity_origin_decisions t ORDER BY 1")
          .getValues("image", String.class)
          .toString();
    }

    private String durableImage() {
      return gsReceiptImage()
          + dsl.fetch(
                  "SELECT to_jsonb(t)::text AS image FROM"
                      + " account_original_new_bound_gameplay_issuances t ORDER BY 1")
              .getValues("image", String.class);
    }

    private String gsReceiptImage() {
      return gs.dsl()
          .fetch(
              "SELECT to_jsonb(t)::text AS image FROM game_session_canonical_binding_transition t"
                  + " ORDER BY 1")
          .getValues("image", String.class)
          .toString();
    }

    private void installConfirmationFault() {
      // Sequence writes survive the deliberately aborted confirmation transaction.
      dsl.execute("CREATE SEQUENCE " + FAULT_SEQUENCE);
      dsl.execute(
          "CREATE FUNCTION "
              + FAULT_FUNCTION
              + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM nextval('"
              + FAULT_SEQUENCE
              + "'); RAISE EXCEPTION 'controlled actual"
              + " final confirmation SQL loss'; RETURN NEW; END; $$");
      dsl.execute(
          "CREATE TRIGGER "
              + FAULT_TRIGGER
              + " BEFORE UPDATE ON account_original_new_bound_gameplay_issuances FOR EACH ROW WHEN"
              + " (OLD.confirmed_admission_at_ms IS NULL AND NEW.confirmed_admission_at_ms IS NOT"
              + " NULL) EXECUTE FUNCTION "
              + FAULT_FUNCTION
              + "()");
    }

    private boolean confirmationFaultReached() {
      return Boolean.TRUE.equals(dsl.fetchValue("SELECT is_called FROM " + FAULT_SEQUENCE));
    }

    private void removeConfirmationFault() {
      dsl.execute(
          "DROP TRIGGER " + FAULT_TRIGGER + " ON account_original_new_bound_gameplay_issuances");
      dsl.execute("DROP FUNCTION " + FAULT_FUNCTION + "()");
      dsl.execute("DROP SEQUENCE " + FAULT_SEQUENCE);
    }

    @Override
    public void close() throws Exception {
      closeFixtureResources(
          () -> {
            if (capacityRead != null) capacityRead.close();
          },
          () -> {
            if (capacityClient != null) capacityClient.close();
          },
          this::stopCapacityServer,
          () -> {
            if (client != null) client.close();
          },
          () -> {
            if (accountServer != null) {
              accountServer.shutdownNow();
              if (!accountServer.awaitTermination(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Account teardown timed out");
            }
          },
          () -> {
            if (finalRead != null) finalRead.close();
          },
          () -> {
            if (reverse != null) reverse.close();
          },
          () -> {
            if (gs != null) gs.close();
          },
          () -> redis.close(),
          () -> {
            if (database != null) database.close();
          });
    }
  }

  private static void closeFixtureResources(AutoCloseable... resources) throws Exception {
    Throwable firstFailure = null;
    for (AutoCloseable resource : resources) {
      try {
        resource.close();
      } catch (Exception | Error failure) {
        if (firstFailure == null) {
          firstFailure = failure;
        } else if (failure != firstFailure) {
          firstFailure.addSuppressed(failure);
        }
      }
    }
    if (firstFailure instanceof Exception exception) throw exception;
    if (firstFailure instanceof Error error) throw error;
  }

  private static void assertPhysicalSession(
      byte[] bytes, CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.Receipt result)
      throws Exception {
    var value = tools.jackson.databind.json.JsonMapper.builder().build().readTree(bytes);
    assertThat(value.path("schemaVersion").asInt()).isEqualTo(2);
    assertThat(value.path("admissionState").asText()).isEqualTo("COMPLETE");
    assertThat(value.path("admissionAt").asLong()).isEqualTo(result.admissionAtMillis());
    assertThat(value.path("continuityBindingExpiresAt").asLong())
        .isEqualTo(result.continuityExpiresAtMillis());
  }

  private static void assertConfirmed(
      CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture.Receipt result,
      Genesis genesis) {
    assertThat(genesis.confirmedAdmissionAtMillis()).isEqualTo(result.admissionAtMillis());
    assertThat(genesis.confirmedContinuityExpiresAtMillis())
        .isEqualTo(result.continuityExpiresAtMillis());
    // Account seals a different domain: final readback plus its ACTIVE registry proof.
    assertThat(genesis.confirmationReadbackSha256())
        .matches("[0-9a-f]{64}")
        .isNotEqualTo(result.finalSessionSha256());
    assertThat(result.continuityExpiresAtMillis() - result.admissionAtMillis()).isEqualTo(120_000L);
  }

  private static void assertSameCredential(
      OriginalNewCredential expected, OriginalNewCredential actual, byte[] originalHandle) {
    byte[] replayHandle = actual.opaqueRebindHandle();
    try {
      assertThat(MessageDigest.isEqual(originalHandle, replayHandle)).isTrue();
    } finally {
      Arrays.fill(replayHandle, (byte) 0);
    }
    assertThat(actual.signedBoundGsACompactJwt().equals(expected.signedBoundGsACompactJwt()))
        .isTrue();
    assertThat(actual.tokenSha256()).isEqualTo(expected.tokenSha256());
    assertThat(actual.tokenJti()).isEqualTo(expected.tokenJti());
    assertThat(actual.lineageId()).isEqualTo(expected.lineageId());
    assertThat(actual.issuanceFence()).isEqualTo(expected.issuanceFence());
    assertThat(actual.originalAckReceiptXid()).isEqualTo(expected.originalAckReceiptXid());
  }

  private static void assertSameRegistry(
      ActiveRegistryReadback expected, ActiveRegistryReadback actual) {
    assertThat(actual.tokenHash()).isEqualTo(expected.tokenHash());
    assertThat(actual.accountId()).isEqualTo(expected.accountId());
    assertThat(actual.jti()).isEqualTo(expected.jti());
    assertThat(actual.tokenExpiryEpochSecond()).isEqualTo(expected.tokenExpiryEpochSecond());
    assertThat(actual.absoluteExpiryMillis()).isEqualTo(expected.absoluteExpiryMillis());
    assertThat(actual.canonicalPendingRecordSha256())
        .isEqualTo(expected.canonicalPendingRecordSha256());
  }

  private static AuthenticateResponse projectRecoveredInitial(InitialGameplayLoginResult result) {
    byte[] token = result.compactJwtBytes();
    try {
      return AuthenticateResponse.newBuilder()
          .setAuthToken(new String(token, StandardCharsets.US_ASCII))
          .setAccountId(result.accountId().toString())
          .setRequestId(result.requestId().toString())
          .setCallerContextId(result.callerContextId().toString())
          .setTokenJti(result.tokenJti().toString())
          .setTokenSha256(result.tokenSha256())
          .setTokenProfile(result.profile())
          .setIssuedAtEpochSeconds(result.issuedAtEpochSecond())
          .setNotBeforeEpochSeconds(result.notBeforeEpochSecond())
          .setExpiresAtEpochSeconds(result.expiresAtEpochSecond())
          .setTokenGeneration(result.tokenGeneration())
          .setIssuanceFence(result.issuanceFence())
          .setAuthorityTupleCanonicalJson(ByteString.copyFrom(result.authorityTupleCanonicalJson()))
          .setOutboxCheckpointsCanonicalJson(
              ByteString.copyFrom(result.outboxCheckpointsCanonicalJson()))
          .setOutboxSourceEventEvidenceCanonicalJson(
              ByteString.copyFrom(result.outboxSourceEventEvidenceCanonicalJson()))
          .build();
    } finally {
      Arrays.fill(token, (byte) 0);
    }
  }

  private static AccountResponseEnvelopeCryptography responseCryptography(Path directory)
      throws Exception {
    Files.createDirectories(directory);
    byte[] key = new byte[32];
    RANDOM.nextBytes(key);
    try {
      Files.writeString(
          directory.resolve("keyring"),
          "firemud-account-response-envelope-keyring-v1\nactive integration-key "
              + Base64.getUrlEncoder().withoutPadding().encodeToString(key)
              + "\n",
          StandardCharsets.US_ASCII);
      return new AccountResponseEnvelopeCryptography(
          new AccountResponseEnvelopeKeyring(directory.toString()));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }
}
