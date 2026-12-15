package net.firedevops.firemud.accountservice.service;

import static integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture.transactionalIssuanceOwner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import integration.net.firedevops.firemud.accountservice.AccountTenantCreatorBootstrapIntegrationFixture;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver;
import net.firedevops.firemud.accountservice.dto.AccountJoinDigest;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayCredentialRequestBinding;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateExpiredException;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationPendingIdentity;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository;
import net.firedevops.firemud.accountservice.repository.AccountJoinOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository.TenantProvenanceKind;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository.VerifiedTenantProvenance;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantAuthorityEventRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.CapacityException;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantEntitlementOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantIdentityResolver;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRoleSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.ApprovedLegacyTenantAssociationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountPlayerAdmissionEntitlementOwner.Request;
import net.firedevops.firemud.accountservice.service.impl.AccountPlayerAdmissionEntitlementGrpcService;
import net.firedevops.firemud.accountservice.service.impl.AccountTenantCapacityGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier.VerifiedCaller;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner.AuthenticatedSignerCorrespondence;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Evidence;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord.AccountAuthoritySnapshot;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord.EvidenceBundleReference;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.ContextClaims;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.FirstPartyConnectContext;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Physical canonical Account/membership/scope/demo composition and lock/commit proof definitions.
 * JWT/JWKS/Redis caller verification and current committed issuance are controlled doubles here;
 * the protected GS/World client is also controlled. This does not prove custody, actual issuance,
 * paid composition or physical published routing. The explicit loopback composition additionally
 * uses the actual Account receiver and Game Session client over mTLS; its LOGIN and target inputs
 * remain controlled doubles, not genuine custody or production activation.
 */
class AccountPlayerAdmissionEntitlementOwnerPostgresIntegrationTest {
  // Syntax-only credential for the explicitly mocked caller verifier, not a signed LOGIN.
  private static final String CONTROLLED_COMPACT_TOKEN = "e30.e30.c2lnbmF0dXJl";
  private static final String NAMESPACE = "player-entitlement-proof";
  private static final String ISSUER = "firemud-account-service";
  private static final String PEER =
      "spiffe://firemud/ns/" + NAMESPACE + "/sa/game-session-service";
  @TempDir Path certificateDirectory;
  private final List<AccountPostgresIntegrationFixture.OwnedDatabase> databases = new ArrayList<>();

  @BeforeAll
  static void preparePostgres() {
    AccountPostgresIntegrationFixture.prepareForkCurrentTemplate();
  }

  @AfterEach
  void dropOwnedDatabases() {
    RuntimeException firstFailure = null;
    for (var database : databases.reversed()) {
      try {
        database.close();
      } catch (RuntimeException closeFailure) {
        if (firstFailure == null) {
          firstFailure = closeFailure;
        } else if (firstFailure != closeFailure) {
          firstFailure.addSuppressed(closeFailure);
        }
      }
    }
    databases.clear();
    if (firstFailure != null) throw firstFailure;
  }

  @Test
  void controlledOwnerReceiverAndGameSessionClientComposeWithoutGrantingAdmission()
      throws Exception {
    var pki =
        LoopbackMtlsTestPki.create(
            certificateDirectory,
            "Controlled player admission composition",
            new LoopbackMtlsTestPki.IdentitySpec("client", PEER, false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "account", "spiffe://firemud/ns/" + NAMESPACE + "/sa/account-service", true));
    for (boolean joined : new boolean[] {false, true}) {
      Fixture f = fixture(joined);
      var request = f.request();
      var expected = f.owner.evaluate(request, CONTROLLED_COMPACT_TOKEN);
      var targetFields = (Map<?, ?>) expected.fields().get("target");
      var sources = (Map<?, ?>) expected.fields().get("sourceReferences");
      // Only the upstream target/custody are doubles. No owner, receiver or consumer is mocked.
      var target = mock(CanonicalPlayableTarget.class);
      when(target.targetNamespace()).thenReturn(NAMESPACE);
      when(target.canonicalTenantId()).thenReturn(f.tenantId);
      when(target.tenantSlug()).thenReturn(f.scope.tenantSlug());
      when(target.worldSlug()).thenReturn(f.scope.worldSlug());
      when(target.realmId()).thenReturn(f.scope.realmId());
      when(target.realmSlug()).thenReturn(f.scope.realmSlug());
      when(target.playableStateNamespaceId()).thenReturn(f.scope.playableStateNamespaceId());
      when(target.playableStateScope()).thenReturn("SHARED");
      when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
      when(target.canonicalGameInstanceId()).thenReturn(f.scope.gameInstanceId());
      when(target.canonicalVersionId())
          .thenReturn(UUID.fromString((String) targetFields.get("canonicalVersionId")));
      when(target.catalogRevision()).thenReturn(f.scope.catalogRevision());
      when(target.pointerVersion()).thenReturn(f.scope.pointerVersion());
      when(target.activeWorldEpoch())
          .thenReturn(Long.parseLong((String) targetFields.get("activeWorldEpoch")));
      when(target.admissionPointerSnapshotDigest())
          .thenReturn((String) sources.get("admissionPointerSnapshotDigest"));
      when(target.ownerProofDigest())
          .thenReturn((String) sources.get("gameSessionOwnerProofDigest"));
      var claims = mock(ContextClaims.class);
      when(claims.expiresAtMillis()).thenReturn(f.baseTime.plusSeconds(120).toEpochMilli());
      var context = mock(FirstPartyConnectContext.class);
      when(context.hasCompleteRoutingScope()).thenReturn(true);
      when(context.claims()).thenReturn(claims);
      when(context.accountId()).thenReturn(f.account.getAccountUuid().toString());
      when(context.connectScopeId()).thenReturn(f.scope.connectScopeId());
      when(context.resolvedTarget()).thenReturn(target);
      var login = mock(CanonicalGameplayLoginResult.class);
      when(login.compactJwtBytes())
          .thenAnswer(invocation -> CONTROLLED_COMPACT_TOKEN.getBytes(StandardCharsets.US_ASCII));
      when(login.evidence())
          .thenReturn(
              new CanonicalGameplayLoginResult.NonSecretEvidence(
                  f.account.getAccountUuid(),
                  UUID.randomUUID(),
                  UUID.fromString((String) sources.get("callerContextId")),
                  UUID.fromString((String) sources.get("callerTokenJti")),
                  controlledTokenDigest(),
                  GameSessionAccountDelegationProfile.PROFILE,
                  f.baseTime.minusSeconds(10).getEpochSecond(),
                  f.baseTime.minusSeconds(10).getEpochSecond(),
                  f.baseTime.plusSeconds(120).getEpochSecond(),
                  "1",
                  "1",
                  ByteString.EMPTY,
                  ByteString.EMPTY,
                  ByteString.EMPTY));
      var receiver = new AccountPlayerAdmissionEntitlementGrpcService(f.owner, NAMESPACE);
      var server =
          receiver.createUnregisteredServer(
              "127.0.0.1:0",
              pki.keyManagerFactory(pki.identity("account")),
              pki.trustManagerFactory());
      server.start();
      long membershipsBefore = f.dsl.fetchCount(DSL.table("account_tenant_membership"));
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setAccountService("localhost:" + server.getPort());
      try (var client =
          new AccountPlayerAdmissionEntitlementClient(
              endpoints,
              pki.clientProperties(certificateDirectory, pki.identity("client")),
              new GrpcChannelFactory(),
              NAMESPACE,
              Clock.fixed(expected.evaluatedAt(), ZoneOffset.UTC))) {
        client.init();
        var evaluationsBefore =
            f.dsl
                .fetch("SELECT evaluation_identity FROM account_tenant_capacity_evaluations")
                .getValues(0, String.class);
        var received = client.read(context, request.requestId(), login, () -> true);
        String receivedIdentity = (String) received.fields().get("evaluationIdentity");
        assertThat(evaluationsBefore).doesNotContain(receivedIdentity);
        assertThat(received.fields().get("snapshotIdentity"))
            .isEqualTo(expected.fields().get("snapshotIdentity"));
        assertThat(
                f.dsl
                    .fetchSingle(
                        "SELECT canonical_evidence FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
                        receivedIdentity)
                    .get(0, byte[].class))
            .containsExactly(received.canonicalBytes());
        assertThat(received.membershipSource().membershipExists()).isEqualTo(joined);
        assertThat(received.membershipSource().gameplayAdmissionAllowed()).isEqualTo(joined);
        assertThat(new String(received.canonicalBytes(), StandardCharsets.UTF_8))
            .doesNotContain(CONTROLLED_COMPACT_TOKEN);
        assertThatThrownBy(() -> client.read(context, UUID.randomUUID(), login, () -> false))
            .isExactlyInstanceOf(io.grpc.StatusRuntimeException.class)
            .satisfies(failure ->
                assertThat(((io.grpc.StatusRuntimeException) failure).getStatus().getCode())
                    .isEqualTo(io.grpc.Status.Code.CANCELLED));
        assertThat(f.dsl.fetchCount(DSL.table("account_tenant_membership")))
            .isEqualTo(membershipsBefore);
      } finally {
        server.shutdownNow();
        assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  private static String controlledTokenDigest() {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(CONTROLLED_COMPACT_TOKEN.getBytes(StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  @Test
  void tenantOperationDemoCapturesCurrentSourceOnActualWritableSerializableConnection() {
    Fixture f = fixture(false);
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
                  .isFalse();
              f.dsl.connection(connection -> {
                assertThat(connection.getTransactionIsolation())
                    .isEqualTo(Connection.TRANSACTION_SERIALIZABLE);
                assertThat(connection.isReadOnly()).isFalse();
              });
              return invocation.callRealMethod();
            })
        .when(f.demos)
        .readCurrent(f.tenantId);
    var owner =
        new AccountTenantOperationEntitlementOwner(
            mock(AccountHostingSubscriptionLifecycleService.class),
            f.demos,
            new DataSourceTransactionManager(f.dataSource),
            Clock.fixed(f.baseTime, ZoneOffset.UTC),
            NAMESPACE);
    var request =
        new AccountTenantOperationEntitlementOwner.Request(
            f.tenantId,
            UUID.randomUUID(),
            "spiffe://firemud/ns/" + NAMESPACE + "/sa/world-management-service");

    var evidence = owner.evaluateDemo(request);

    assertThat(evidence.fields())
        .containsEntry("variant", "TENANT_OPERATION")
        .containsEntry("sourceKind", "NON_PAID_DEMO")
        .containsEntry("tenantId", f.tenantId.toString())
        .containsEntry("requestId", request.requestId().toString());
  }

  @Test
  void runOwnedFixtureTargetCapturesTheFixtureSourceShape() {
    Fixture f = fixture(false);
    controlledTarget(f.targets, true);
    var value = f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN);
    assertThat(value.isRunOwnedFixtureSource()).isTrue();
    assertThat(((Map<?, ?>) value.fields().get("target")).get("targetClass"))
        .isEqualTo("PUBLIC_PRODUCTION");
    var references = (Map<?, ?>) value.fields().get("sourceReferences");
    assertThat(references.get("fixturePolicySealDigest")).isEqualTo("sha256:" + "d".repeat(64));
    assertThat(references.get("fixtureLifecycleDigest"))
        .isEqualTo(
            RuntimePlayerAdmissionEntitlementEvidence.digestBytes(
                "controlled-fixture-world-source".getBytes(StandardCharsets.UTF_8)));
    assertThat(references.get("worldRowVersion")).isEqualTo("3");
    assertThat(references.containsKey("worldCaptureId")).isFalse();
    assertThat(references.containsKey("publishedPolicySetDigest")).isFalse();
    assertThat(references.containsKey("worldLifecycleDigest")).isFalse();
    assertThat(RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(value.canonicalBytes()))
        .isEqualTo(value);
  }

  @Test
  void actualAbsenceBaselineReturnsNonadmittingPlayerEvidenceWithoutCreatingMembership() {
    Fixture f = fixture(false);
    long before = f.dsl.fetchCount(DSL.table("account_tenant_membership"));
    var value = f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN);
    assertThat(value.fields()).containsEntry("variant", "PLAYER_ADMISSION");
    assertThat(value.membershipSource().accountId())
        .isEqualTo(f.account.getAccountUuid().toString());
    assertThat(value.membershipSource().tenantId()).isEqualTo(f.tenantId.toString());
    assertThat(value.membershipSource().membershipExists()).isFalse();
    assertThat(value.membershipSource().membershipLifecycleState()).isEqualTo("MISSING");
    assertThat(value.membershipSource().gameplayAdmissionAllowed()).isFalse();
    assertThat(value.fields()).containsEntry("sourceKind", "NON_PAID_DEMO");
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_membership"))).isEqualTo(before);
    var missing =
        f.transaction.execute(
            status -> f.memberships.findFreshMembership(f.account.getAccountUuid(), f.tenantId));
    assertThat(missing).isEmpty();
    assertThat(value.membershipSource().checkpoints())
        .anySatisfy(checkpoint -> {
          assertThat(checkpoint.outboxStreamKey()).contains("membership/");
          assertThat(checkpoint.outboxSequence()).isEqualTo("0");
        });
    assertThat(value.membershipSource().sourceEvidence()).isNotEmpty();
  }

  @Test
  void postCommitClockQueryIsCancelledAndReleasesItsConnection() {
    var clockReads = new AtomicInteger();
    var blockedBackend = new AtomicInteger();
    Fixture f =
        fixture(
            false,
            Clock.systemUTC(),
            new org.jooq.impl.DefaultExecuteListener() {
              @Override
              public void renderEnd(org.jooq.ExecuteContext context) {
                if (!"SELECT clock_timestamp() AS observed_at".equals(context.sql())
                    || clockReads.incrementAndGet() != 2) return;
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                try (var statement = context.connection().createStatement();
                    var result = statement.executeQuery("SELECT pg_backend_pid()")) {
                  assertThat(result.next()).isTrue();
                  blockedBackend.set(result.getInt(1));
                } catch (SQLException failure) {
                  throw new IllegalStateException(failure);
                }
                context.sql("SELECT clock_timestamp() AS observed_at FROM pg_sleep(15)");
              }
            });
    long started = System.nanoTime();
    assertThatThrownBy(() -> f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class, failure -> assertThat(failure.getSQLState()).isEqualTo("57014"));
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    assertThat(blockedBackend.get()).isPositive();
    org.awaitility.Awaitility.await("PostgreSQL backend released")
        .atMost(Duration.ofSeconds(3))
        .until(() ->
            !f.dsl.fetchExists(
                DSL.selectOne().from("pg_stat_activity").where("pid = ?", blockedBackend.get())));
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_evaluations"))).isOne();
  }

  @Test
  void paidDeadlinePreservesOnlyTheEarlierBoundAgainstActualPostgresTime() {
    Fixture f = fixture(false);
    f.transaction.executeWithoutResult(status -> {
      Instant stamp = databaseNow(f.dsl);
      Instant cutoff = stamp.plusSeconds(20);
      assertThat(
              AccountPlayerAdmissionEntitlementOwner.conservativePaidReceiptDeadline(
                  cutoff, stamp, stamp.plusSeconds(5)))
          .isEqualTo(stamp.plusSeconds(15));
      assertThat(
              AccountPlayerAdmissionEntitlementOwner.conservativePaidReceiptDeadline(
                  cutoff, stamp, stamp.minusSeconds(5)))
          .isEqualTo(cutoff);
      assertThatThrownBy(() ->
              AccountPlayerAdmissionEntitlementOwner.conservativePaidReceiptDeadline(
                  cutoff, stamp, cutoff))
          .isInstanceOf(AccountPlayerAdmissionEntitlementOwner.SourceUnavailableException.class);
      assertThatThrownBy(() ->
              AccountPlayerAdmissionEntitlementOwner.conservativePaidReceiptDeadline(
                  stamp, stamp, stamp.minusSeconds(5)))
          .isInstanceOf(AccountPlayerAdmissionEntitlementOwner.SourceUnavailableException.class);
    });
  }

  @Test
  void capacityEvaluationUsesDatabaseTimeWhenApplicationClockLeadsDatabaseTime() {
    MutableClock aheadOfDatabase = new MutableClock(Instant.EPOCH, ZoneOffset.UTC);
    Fixture f = fixture(false, aheadOfDatabase);
    Instant databaseBeforeEvaluation = databaseNow(f.dsl);
    aheadOfDatabase.setInstant(databaseBeforeEvaluation.plusSeconds(30));
    assertThat(aheadOfDatabase.instant()).isAfter(databaseBeforeEvaluation);
    var value = f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN);
    Instant databaseAfterEvaluation = databaseNow(f.dsl);
    assertThat(value.evaluatedAt()).isAfterOrEqualTo(databaseBeforeEvaluation);
    assertThat(value.evaluatedAt()).isBeforeOrEqualTo(databaseAfterEvaluation);

    var target = (Map<?, ?>) value.fields().get("target");
    var sourceReferences = (Map<?, ?>) value.fields().get("sourceReferences");
    assertThat(target.get("evaluatedAt")).isEqualTo(f.scope.evaluatedAt());
    assertThat(target.get("connectScopeExpiresAt")).isEqualTo(f.scope.connectScopeExpiresAt());
    assertThat(sourceReferences.get("scopeDigest")).isEqualTo(AccountJoinDigest.scopeV2(f.scope));

    var retained =
        f.dsl.fetchOne(
            "SELECT canonical_evidence, evaluated_at, expires_at "
                + "FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
            value.fields().get("evaluationIdentity"));
    assertThat(retained).isNotNull();
    assertThat(retained.get("canonical_evidence", byte[].class))
        .containsExactly(value.canonicalBytes());
    assertThat(AccountTenantCapacityRepository.time(retained, "evaluated_at"))
        .isEqualTo(value.evaluatedAt());
    assertThat(AccountTenantCapacityRepository.time(retained, "expires_at"))
        .isEqualTo(
            value.validUntil().isBefore(value.evaluatedAt().plusSeconds(15))
                ? value.validUntil()
                : value.evaluatedAt().plusSeconds(15));

    var capacity = new AccountTenantCapacityRepository(f.dsl);
    f.transaction.executeWithoutResult(status -> capacity.requireFresh(Evidence.player(value)));
  }

  @Test
  void capacityEvaluationRefusesWhenElapsedTimeConsumesFinalApplicationClockMargin() {
    var clockReads = new AtomicInteger();
    var applicationCutoff = new AtomicReference<Instant>();
    var finalSample = new AtomicBoolean();
    var applicationClock = mock(Clock.class);
    when(applicationClock.instant())
        .thenAnswer(ignored -> {
          if (!finalSample.get()) return Instant.now();
          Instant sampledAt = applicationCutoff.get().minus(1, ChronoUnit.MICROS);
          Thread.sleep(Duration.ofMillis(20));
          return sampledAt;
        });
    Fixture f =
        fixture(
            false,
            applicationClock,
            new org.jooq.impl.DefaultExecuteListener() {
              @Override
              public void renderEnd(org.jooq.ExecuteContext context) {
                if ("SELECT clock_timestamp() AS observed_at".equals(context.sql())
                    && clockReads.incrementAndGet() == 2) {
                  finalSample.set(true);
                }
              }
            });
    applicationCutoff.set(f.baseTime.plusSeconds(120).truncatedTo(ChronoUnit.SECONDS));

    assertThatThrownBy(() -> f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN))
        .isInstanceOf(AccountPlayerAdmissionEntitlementOwner.SourceUnavailableException.class);
    assertThat(finalSample).isTrue();
  }

  @Test
  void capacityEvaluationUsesDatabaseTimeWhenApplicationClockTrailsDatabaseTime() {
    MutableClock behindDatabase = new MutableClock(Instant.EPOCH, ZoneOffset.UTC);
    Fixture f = fixture(false, behindDatabase);
    Instant databaseBeforeEvaluation = databaseNow(f.dsl);
    behindDatabase.setInstant(databaseBeforeEvaluation.plusSeconds(-5));
    var value = f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN);
    Instant databaseAfterEvaluation = databaseNow(f.dsl);
    assertThat(behindDatabase.instant()).isBefore(databaseBeforeEvaluation);
    assertThat(value.evaluatedAt()).isAfterOrEqualTo(databaseBeforeEvaluation);
    assertThat(value.evaluatedAt()).isBeforeOrEqualTo(databaseAfterEvaluation);

    var retained =
        f.dsl.fetchOne(
            "SELECT canonical_evidence, evaluated_at, expires_at "
                + "FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
            value.fields().get("evaluationIdentity"));
    assertThat(retained).isNotNull();
    assertThat(retained.get("canonical_evidence", byte[].class))
        .containsExactly(value.canonicalBytes());
    assertThat(AccountTenantCapacityRepository.time(retained, "evaluated_at"))
        .isEqualTo(value.evaluatedAt());

    var capacity = new AccountTenantCapacityRepository(f.dsl);
    f.transaction.executeWithoutResult(status -> capacity.requireFresh(Evidence.player(value)));
  }

  @Test
  void actualFirstJoinRetainsItsPositiveMembershipAndExactScopeBinding() {
    Fixture f = fixture(true);
    var value = f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN);
    assertThat(value.membershipSource().membershipExists()).isTrue();
    assertThat(value.membershipSource().membershipVersion())
        .containsExactlyEntriesOf(Map.of(f.tenantId.toString(), "2"));
    assertThat(value.membershipSource().membershipAuthorityGeneration()).isEqualTo("1");
    assertThat(value.membershipSource().gameplayAdmissionAllowed()).isTrue();
    var retained =
        f.dsl.fetchOne(
            "SELECT canonical_evidence, snapshot_identity FROM account_tenant_capacity_evaluations"
                + " WHERE evaluation_identity = ?",
            value.fields().get("evaluationIdentity"));
    assertThat(retained).isNotNull();
    byte[] retainedEvidence = retained.get("canonical_evidence", byte[].class);
    assertThat(
            new String(retainedEvidence, StandardCharsets.UTF_8).contains(f.scope.connectScopeId()))
        .isFalse();
    assertThat(retainedEvidence).containsExactly(value.canonicalBytes());
    var decoded = RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(retainedEvidence);
    assertThat(decoded.verifiedConnectScopeTokenHash())
        .isEqualTo(AccountJoinDigest.tokenHash(f.scope.connectScopeId()));
    assertThat(decoded.fields()).doesNotContainKey("verifiedConnectScopeId");
    assertThat(retained.get("snapshot_identity", String.class))
        .isEqualTo(value.fields().get("snapshotIdentity"));
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    // This old fixture tenant was imported before creator completion. Eligibility evaluation
    // never invents an empty capacity baseline for it.
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isZero();
    var binding = (Map<?, ?>) value.fields().get("target");
    assertThat(binding.get("realmId")).isEqualTo(f.scope.realmId().toString());
    assertThat(binding.get("playableStateNamespaceId"))
        .isEqualTo(f.scope.playableStateNamespaceId().toString());
    assertThat(binding.get("gameInstanceId")).isEqualTo(f.scope.gameInstanceId().toString());
    assertThat(binding.get("catalogRevision")).isEqualTo("7");
    assertThat(binding.get("pointerVersion")).isEqualTo("3");
    assertThat(value.toString()).doesNotContain(f.scope.connectScopeId(), CONTROLLED_COMPACT_TOKEN);
  }

  @Test
  void exactCapacityRefusalRemainsReadableAfterHeadroomReturnsAndEvaluationExpires()
      throws Exception {
    Fixture f = fixture(true, true);
    var firstHold = capacityRequest(f);
    long quota = firstHold.evidence().quota();
    assertThat(quota).isBetween(1L, 10L);
    var firstReservation = f.capacityOwner.commit(firstHold, PEER);
    assertThat(firstReservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
    for (long used = 1; used < quota; used++) {
      var occupying = capacityRequest(f);
      var reserved = f.capacityOwner.commit(occupying, PEER);
      assertThat(reserved.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      var retained = f.capacityOwner.readRetainedAdmissionOutcome(occupying, PEER);
      assertThat(retained.reservation()).isEqualTo(reserved);
      assertThat(retained.denial()).isNull();
    }
    String readUsage =
        "SELECT held_units, used_units, usage_revision FROM account_tenant_capacity_usage"
            + " WHERE tenant_uuid=? AND owner_service='game-session-service'";
    var usageBeforeDenial = f.dsl.fetchSingle(readUsage, f.tenantId).intoMap();
    assertThat(usageBeforeDenial)
        .containsEntry("held_units", quota)
        .containsEntry("used_units", 0L);
    var request = capacityRequest(f);
    assertThat(request.evidence().quota()).isEqualTo(quota);
    UUID requestId = request.identity().requestId();
    var bothReadOriginal = new CountDownLatch(2);
    doAnswer(
            invocation -> {
              // Both SERIALIZABLE snapshots miss the denial before either can lock the account.
              bothReadOriginal.countDown();
              assertThat(bothReadOriginal.await(5, TimeUnit.SECONDS)).isTrue();
              return invocation.callRealMethod();
            })
        .when(f.capacityAccounts)
        .findByAccountUuidForUpdate(f.account.getAccountUuid());
    java.util.Objects.requireNonNull(
            f.dataSource.getConnectionProperties(), "fixture connection properties")
        .setProperty("socketTimeout", "8");
    var executor = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
    var first = executor.submit(() -> requireQuotaDenial(f, request));
    var second = executor.submit(() -> requireQuotaDenial(f, request));
    UUID decision;
    try (AutoCloseable stopWorkers =
        () -> {
          first.cancel(true);
          second.cancel(true);
          executor.shutdownNow();
          assertThat(executor.awaitTermination(10, TimeUnit.SECONDS))
              .as("quota test workers terminated")
              .isTrue();
        }) {
      decision = first.get(10, TimeUnit.SECONDS);
      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(decision);
    }
    assertThat(f.dsl.fetchSingle(readUsage, f.tenantId).intoMap()).isEqualTo(usageBeforeDenial);
    String readDenial =
        "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions"
            + " WHERE tenant_uuid=? AND request_id=? AND admission_id=?";
    Object[] identity = {f.tenantId, requestId, request.identity().admissionId()};
    var retained = f.dsl.fetchSingle(readDenial, identity).intoMap();
    assertThat(retained)
        .containsEntry("decision", "NO_ACCEPT")
        .containsEntry("refusal_code", "CAPACITY_QUOTA_EXCEEDED")
        .containsEntry("decision_id", decision);
    String countDeniedReservations =
        "SELECT count(*) AS n FROM account_tenant_capacity_reservations"
            + " WHERE tenant_uuid=? AND request_id=? AND admission_id=?";
    assertThat(f.dsl.fetchSingle(countDeniedReservations, identity).get("n", Long.class)).isZero();

    var recovery = capacityRecoveryWithControlledNoExecution(f);
    Instant evaluationExpiresAt = request.evidence().expiresAt();
    assertThat(f.clock.instant()).isBefore(evaluationExpiresAt);
    f.clock.setInstant(evaluationExpiresAt.plus(1, ChronoUnit.MICROS));
    assertThat(f.clock.instant()).isAfter(evaluationExpiresAt);
    awaitDatabaseExpiry(f.dsl, evaluationExpiresAt);
    var heldWindow =
        f.dsl.fetchSingle(
            "SELECT clock_timestamp() AS observed_at, reconcile_deadline "
                + "FROM account_tenant_capacity_reservations WHERE reservation_id = ?",
            firstReservation.reservationId());
    Instant observedAt = heldWindow.get("observed_at", OffsetDateTime.class).toInstant();
    assertThat(observedAt).isAfterOrEqualTo(firstHold.evidence().expiresAt());
    assertThat(observedAt)
        .isBefore(heldWindow.get("reconcile_deadline", OffsetDateTime.class).toInstant());
    assertThat(
            recovery
                .reconcile(firstHold, AccountTenantCapacityRecoveryWorker.NoCommitAction.RELEASE)
                .state())
        .isEqualTo(TenantCapacityAdmission.State.RELEASED);
    var usageBeforeReplay = f.dsl.fetchSingle(readUsage, f.tenantId).intoMap();
    assertThat(usageBeforeReplay)
        .containsEntry("held_units", quota - 1)
        .containsEntry("used_units", 0L);
    // The exact durable refusal must win over both returned quota headroom and expired evidence.
    var retainedReservations =
        f.dsl
            .fetch(
                "SELECT *, xmin::text AS row_version FROM account_tenant_capacity_reservations "
                    + "ORDER BY reservation_id")
            .intoMaps();
    var retainedSlots =
        f.dsl
            .fetch(
                "SELECT tenant_uuid, slot, decision_id "
                    + "FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ?",
                f.tenantId)
            .intoMaps();
    assertThat(retainedSlots).hasSize(1);
    assertThat(retainedSlots.get(0)).containsEntry("decision_id", decision);
    var pki =
        LoopbackMtlsTestPki.create(
            certificateDirectory,
            "Retained quota denial read",
            new LoopbackMtlsTestPki.IdentitySpec("client", PEER, false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "account", "spiffe://firemud/ns/" + NAMESPACE + "/sa/account-service", true));
    var server =
        new AccountTenantCapacityGrpcService(f.capacityOwner, NAMESPACE)
            .createUnregisteredServer(
                "127.0.0.1:0",
                pki.keyManagerFactory(pki.identity("account")),
                pki.trustManagerFactory())
            .start();
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService("localhost:" + server.getPort());
    try (var recovered =
        new AccountTenantCapacityClient(
            endpoints,
            pki.clientProperties(certificateDirectory, pki.identity("client")),
            new GrpcChannelFactory(),
            NAMESPACE,
            f.clock)) {
      recovered.init();
      var refusal = recovered.readRetainedAdmissionDenial(request, f.clock.millis() + 5_000L);
      assertThat(refusal.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
      assertThat(refusal.durableDenialId()).isEqualTo(decision);
    } finally {
      server.shutdownNow();
      assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
    assertThatThrownBy(() -> f.capacityOwner.commit(request, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            error -> {
              assertThat(error.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
              assertThat(error.durableDenialId()).isEqualTo(decision);
            });
    assertThat(f.dsl.fetchSingle(readUsage, f.tenantId).intoMap()).isEqualTo(usageBeforeReplay);
    assertThat(f.dsl.fetchSingle(readDenial, identity).intoMap())
        .usingRecursiveComparison()
        .isEqualTo(retained);
    assertThat(
            f.dsl
                .fetch(
                    "SELECT *, xmin::text AS row_version FROM account_tenant_capacity_reservations "
                        + "ORDER BY reservation_id")
                .intoMaps())
        .usingRecursiveComparison()
        .isEqualTo(retainedReservations);
    assertThat(
            f.dsl
                .fetch(
                    "SELECT tenant_uuid, slot, decision_id "
                        + "FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ?",
                    f.tenantId)
                .intoMaps())
        .isEqualTo(retainedSlots);
    assertThat(f.dsl.fetchCount(DSL.table("account_capacity_origin_decisions")))
        .isEqualTo(Math.toIntExact(quota + 1));
    assertThat(f.dsl.fetchSingle(countDeniedReservations, identity).get("n", Long.class)).isZero();
  }

  @Test
  void expiredOriginalEvaluationRetainsOnlyTheExactDenial() {
    Fixture f = fixture(true, true);
    var request = capacityRequest(f);
    var expiry = request.evidence().expiresAt();
    awaitDatabaseExpiry(f.dsl, expiry);
    String usage =
        "SELECT held_units, used_units, usage_revision FROM account_tenant_capacity_usage"
            + " WHERE tenant_uuid=? AND owner_service='game-session-service'";
    var originalUsage = f.dsl.fetchSingle(usage, f.tenantId).intoMap();

    // PostgreSQL already shows the evaluation expired, so the owner denies before it reads the
    // delegation or connect scope. Live sources are read delegation first, so a delegation
    // read here would mean the denial no longer precedes source qualification.
    f.onCapacitySourceRead.set(candidate -> {
      throw new AssertionError("Expired evaluation must not read live sources");
    });
    var decisionId = new AtomicReference<UUID>();
    assertThatThrownBy(() -> f.capacityOwner.commit(request, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            error -> {
              assertThat(error.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
              assertThat(error.durableDenialId()).isNotNull();
              decisionId.set(error.durableDenialId());
            });

    assertThat(f.onCapacitySourceRead.getAndSet(null)).as("no live source read").isNotNull();
    var retained = f.capacityOwner.readRetainedAdmissionOutcome(request, PEER).denial();
    assertThat(retained.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
    assertThat(retained.durableDenialId()).isEqualTo(decisionId.get());
    assertThatThrownBy(() -> f.capacityOwner.commit(request, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            error -> {
              assertThat(error.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
              assertThat(error.durableDenialId()).isEqualTo(decisionId.get());
            });
    assertThat(f.dsl.fetchSingle(usage, f.tenantId).intoMap()).isEqualTo(originalUsage);
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    assertThat(f.dsl.fetchCount(DSL.table("account_capacity_origin_refusal_slots"))).isOne();
  }

  @Test
  void delegationExpiryDuringQualificationCommitsExactDenialAndSlot() {
    Fixture f = fixture(true, true);
    var request = capacityRequest(f);
    var original = capacityRows(f.dsl);
    f.onCapacitySourceRead.set(candidate -> {
      assertThat(databaseNow(f.dsl)).isBefore(request.evidence().expiresAt());
      awaitDatabaseExpiry(
          DSL.using(f.dataSource, SQLDialect.POSTGRES), request.evidence().expiresAt());
      var tokenExpiry = Instant.ofEpochSecond(candidate.identity().expiresAtEpochSecond());
      f.clock.setInstant(
          tokenExpiry.isAfter(request.evidence().expiresAt())
              ? tokenExpiry
              : request.evidence().expiresAt());
      throw new CommittedCandidateExpiredException(candidate);
    });

    // This case tests receipt commit across actual source expiry, independent of the
    // separately tested production transaction-time limit.
    f.allowControlledClockCrossing = true;
    f.clock.setInstant(databaseNow(f.dsl));
    assertThat(f.clock.instant()).isBefore(request.evidence().expiresAt());
    var decisionId = new AtomicReference<UUID>();
    assertThatThrownBy(() -> f.capacityOwner.commit(request, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            error -> {
              assertThat(error.code())
                  .withFailMessage(
                      "Unexpected refusal %s at %s", error.code(), error.getStackTrace()[0])
                  .isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
              assertThat(error.durableDenialId()).isNotNull();
              decisionId.set(error.durableDenialId());
            });
    assertThat(f.onCapacitySourceRead).hasValue(null);
    var retained = f.capacityOwner.readRetainedAdmissionOutcome(request, PEER);
    assertThat(retained.reservation()).isNull();
    assertThat(retained.denial().durableDenialId()).isEqualTo(decisionId.get());
    assertThat(f.dsl.fetchCount(DSL.table("account_capacity_origin_refusal_slots"))).isOne();
    assertThat(capacityRows(f.dsl).get("usage")).isEqualTo(original.get("usage"));
    assertThat(capacityRows(f.dsl).get("reservations")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void deferredEvaluationExpiryRollsBackAccountReservationOrRearm(boolean rearm) {
    Fixture f = fixture(true, true);
    var entitlementRequest = f.request();
    var prior = capacityRequest(f, entitlementRequest);
    var next = prior;
    UUID reservationId = null;
    UUID claimOwner = null;
    long claimFence = 0;
    Instant claimExpiry = null;
    var recovery =
        new AccountTenantCapacityRecoveryWorker(
            f.capacityOwner,
            f.dsl,
            (request, reservation, deadline) ->
                new AccountTenantCapacityRecoveryWorker.Observation(
                    PEER,
                    reservation,
                    net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(
                        request),
                    AccountTenantCapacityRecoveryWorker.Disposition
                        .NOT_EXECUTED_AFTER_AUTHORIZATION,
                    request.admissionAttemptId(),
                    7,
                    "sha256:" + "e".repeat(64),
                    "controlled-owner-no-execution".getBytes(StandardCharsets.US_ASCII)),
            databaseClock(f.dsl));
    if (rearm) {
      var reservation = f.capacityOwner.commit(prior, PEER);
      assertThat(reservation.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      reservationId = reservation.reservationId();
      assertThat(
              recovery
                  .reconcile(
                      prior, AccountTenantCapacityRecoveryWorker.NoCommitAction.RETAIN_FOR_REARM)
                  .state())
          .isEqualTo(TenantCapacityAdmission.State.RESERVED);
      next = freshRearmRequest(f, entitlementRequest, prior);
      assertThat(next.evidence().evaluationIdentity())
          .isNotEqualTo(prior.evidence().evaluationIdentity());
      // Advance the same recovery worker's claim after evaluation capture.
      awaitDatabaseExpiry(f.dsl, f.clock.instant().plusSeconds(3));
      recovery.reconcile(
          prior, AccountTenantCapacityRecoveryWorker.NoCommitAction.RETAIN_FOR_REARM);
      var claim =
          f.dsl.fetchSingle(
              "SELECT recovery_owner, recovery_claim_fence, recovery_claim_expires_at FROM account_tenant_capacity_reservations");
      claimOwner = claim.get("recovery_owner", UUID.class);
      claimFence = claim.get("recovery_claim_fence", Long.class);
      claimExpiry =
          claim.get("recovery_claim_expires_at", java.time.OffsetDateTime.class).toInstant();
      assertThat(claimExpiry).isAfter(next.evidence().expiresAt());
    }
    var attempt = next;
    var recoveryOwner = claimOwner;
    var recoveryFence = claimFence;
    var recoveryExpiry = claimExpiry;
    var original = capacityRows(f.dsl);
    f.allowControlledClockCrossing = true;
    var beforeCommitReached = new AtomicBoolean();
    f.onCapacitySourceRead.set(candidate ->
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void beforeCommit(boolean readOnly) {
                assertThat(readOnly).isFalse();
                assertThat(
                        f.dsl
                            .fetchSingle(
                                "SELECT admission_attempt_id FROM account_tenant_capacity_reservations")
                            .get("admission_attempt_id", UUID.class))
                    .isEqualTo(attempt.admissionAttemptId());
                assertThat(f.dsl.fetchCount(DSL.table("account_capacity_origin_decisions")))
                    .isEqualTo(rearm ? 2 : 1);
                assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_attempt_history")))
                    .isEqualTo(rearm ? 1 : 0);
                assertThat(databaseNow(f.dsl)).isBefore(attempt.evidence().expiresAt());
                // The independent connection polls PostgreSQL time without touching staged rows.
                var outsideTransaction = DSL.using(f.dataSource, SQLDialect.POSTGRES);
                awaitDatabaseExpiry(outsideTransaction, attempt.evidence().expiresAt());
                if (rearm) {
                  assertThat(databaseNow(outsideTransaction)).isBefore(recoveryExpiry);
                }
                beforeCommitReached.set(true);
              }
            }));
    // Keep the full staging window; the independent database wait crosses expiry at commit.
    assertThatThrownBy(
            () -> {
              if (rearm) f.capacityOwner.rearm(prior, attempt, recoveryOwner, recoveryFence);
              else f.capacityOwner.commit(attempt, PEER);
            })
        .isInstanceOfSatisfying(
            CapacityException.class,
            error -> {
              assertThat(error.code()).isEqualTo(Failure.CAPACITY_ADMISSION_STALE);
              assertThat(error.durableDenialId()).isNull();
            });
    assertThat(beforeCommitReached).isTrue();
    assertThat(capacityRows(f.dsl)).usingRecursiveComparison().isEqualTo(original);

    if (!rearm) {
      f.clock.setInstant(attempt.evidence().expiresAt());
      var decision = new AtomicReference<UUID>();
      assertThatThrownBy(() -> f.capacityOwner.commit(attempt, PEER))
          .isInstanceOfSatisfying(
              CapacityException.class,
              error -> {
                assertThat(error.code()).isEqualTo(Failure.CAPACITY_EVALUATION_EXPIRED);
                assertThat(error.durableDenialId()).isNotNull();
                decision.set(error.durableDenialId());
              });
      var retained = f.capacityOwner.readRetainedAdmissionOutcome(attempt, PEER);
      assertThat(retained.reservation()).isNull();
      assertThat(retained.denial().durableDenialId()).isEqualTo(decision.get());
      assertThat(f.dsl.fetchCount(DSL.table("account_capacity_origin_refusal_slots"))).isOne();
    } else {
      var fresh = freshRearmRequest(f, entitlementRequest, prior);
      var committed = recovery.rearm(prior, fresh);
      assertThat(committed.state()).isEqualTo(TenantCapacityAdmission.State.RESERVED);
      assertThat(committed.reservationId()).isEqualTo(reservationId);
      assertThat(committed.admissionAttemptId()).isEqualTo(fresh.admissionAttemptId());
      assertThat(committed.capacityRearmFence()).isEqualTo(fresh.capacityRearmFence());
      assertThat(f.capacityOwner.commit(fresh, PEER)).isEqualTo(committed);
      assertThat(capacityRows(f.dsl).get("usage"))
          .usingRecursiveComparison()
          .isEqualTo(original.get("usage"));
    }
  }

  private static TenantCapacityAdmission.Request freshRearmRequest(
      Fixture f, Request entitlementRequest, TenantCapacityAdmission.Request prior) {
    return new TenantCapacityAdmission.Request(
            prior.identity(),
            UUID.randomUUID(),
            prior.capacityRearmFence() + 1,
            prior.targetNamespace(),
            prior.context(),
            prior.operation(),
            prior.priorShape(),
            prior.requestedShape(),
            capacityEvidence(f, entitlementRequest),
            prior.capacityDelta(),
            null)
        .withDigest();
  }

  private static Map<String, List<Map<String, Object>>> capacityRows(DSLContext dsl) {
    return Map.of(
        "usage", dsl.fetch("SELECT * FROM account_tenant_capacity_usage").intoMaps(),
        "reservations", dsl.fetch("SELECT * FROM account_tenant_capacity_reservations").intoMaps(),
        "origins", dsl.fetch("SELECT * FROM account_capacity_origin_decisions").intoMaps(),
        "attemptHistory",
            dsl.fetch("SELECT * FROM account_tenant_capacity_attempt_history").intoMaps(),
        "refusalSlots",
            dsl.fetch("SELECT * FROM account_capacity_origin_refusal_slots").intoMaps());
  }

  private static UUID requireQuotaDenial(Fixture f, TenantCapacityAdmission.Request request) {
    var denial =
        org.assertj.core.api.Assertions.catchThrowableOfType(
            CapacityException.class, () -> f.capacityOwner.commit(request, PEER));
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    assertThat(denial).isNotNull();
    assertThat(denial.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
    assertThat(denial.durableDenialId()).isNotNull();
    return denial.durableDenialId();
  }

  private static void awaitDatabaseExpiry(DSLContext dsl, Instant expiry) {
    org.awaitility.Awaitility.await("PostgreSQL reaches the retained evaluation expiry")
        .atMost(java.time.Duration.ofSeconds(20))
        .until(() -> !databaseNow(dsl).isBefore(expiry));
  }

  @Test
  void exactRetainedOutcomeReplaysOnlyTheCurrentProofBackedRearmedAttempt() throws Exception {
    Fixture f = fixture(true, true);
    var entitlementRequest = f.request();
    var original = capacityRequest(f, entitlementRequest);
    var initial = f.capacityOwner.commit(original, PEER);
    var recovery = capacityRecoveryWithControlledNoExecution(f);
    recovery.reconcile(
        original, AccountTenantCapacityRecoveryWorker.NoCommitAction.RETAIN_FOR_REARM);
    // Build the rearm attempt from fresh evidence after reconciliation, so the evaluation
    // window cannot elapse before rearm.
    var next = freshRearmRequest(f, entitlementRequest, original);

    String imageSql =
        """
        SELECT (
            SELECT jsonb_agg(to_jsonb(r) || jsonb_build_object('xmin', r.xmin::text)
                ORDER BY r.reservation_id)
            FROM account_tenant_capacity_reservations r
        )::text, (
            SELECT jsonb_agg(to_jsonb(d) || jsonb_build_object('xmin', d.xmin::text)
                ORDER BY d.decision_id)
            FROM account_capacity_origin_decisions d
        )::text, (
            SELECT jsonb_agg(to_jsonb(u) || jsonb_build_object('xmin', u.xmin::text)
                ORDER BY u.tenant_uuid, u.owner_service)
            FROM account_tenant_capacity_usage u
        )::text, (
            SELECT jsonb_agg(to_jsonb(h) || jsonb_build_object('xmin', h.xmin::text)
                ORDER BY to_jsonb(h)::text)
            FROM account_tenant_capacity_attempt_history h
        )::text, (
            SELECT jsonb_agg(to_jsonb(e) || jsonb_build_object('xmin', e.xmin::text)
                ORDER BY to_jsonb(e)::text)
            FROM account_tenant_capacity_recovery_evidence e
        )::text
        """;
    var preRearm = f.dsl.fetchSingle(imageSql).intoList();
    assertThatThrownBy(() -> f.capacityOwner.readRetainedAdmissionOutcome(next, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
    assertThat(f.dsl.fetchSingle(imageSql).intoList()).isEqualTo(preRearm);
    var rearmed = recovery.rearm(original, next);
    assertThat(rearmed.reservationId()).isEqualTo(initial.reservationId());
    assertThat(rearmed.reservationFence()).isEqualTo(initial.reservationFence() + 1);

    var before = f.dsl.fetchSingle(imageSql).intoList();

    var retained = f.capacityOwner.readRetainedAdmissionOutcome(next, PEER);
    assertThat(retained.reservation()).isEqualTo(rearmed);
    assertThat(retained.denial()).isNull();
    assertThatThrownBy(() -> f.capacityOwner.readRetainedAdmissionOutcome(original, PEER))
        .isInstanceOfSatisfying(
            CapacityException.class,
            failure -> assertThat(failure.code()).isEqualTo(Failure.ENTITLEMENT_UNAVAILABLE));
    assertThat(f.dsl.fetchSingle(imageSql).intoList()).isEqualTo(before);
  }

  private static AccountTenantCapacityRecoveryWorker capacityRecoveryWithControlledNoExecution(
      Fixture f) {
    // The external no-execution observation is controlled; all Account storage mutations are real.
    return new AccountTenantCapacityRecoveryWorker(
        f.capacityOwner,
        f.dsl,
        (occupying, reservation, deadline) ->
            new AccountTenantCapacityRecoveryWorker.Observation(
                PEER,
                reservation,
                net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(
                    occupying),
                AccountTenantCapacityRecoveryWorker.Disposition.NOT_EXECUTED_AFTER_AUTHORIZATION,
                occupying.admissionAttemptId(),
                7,
                "sha256:" + "e".repeat(64),
                "controlled-owner-no-execution".getBytes(StandardCharsets.US_ASCII)),
        databaseClock(f.dsl));
  }

  private static Clock databaseClock(DSLContext dsl) {
    // Recovery claim windows use PostgreSQL time independently of the controlled Account clock.
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> databaseNow(dsl));
    return clock;
  }

  private static TenantCapacityAdmission.Evidence capacityEvidence(Fixture f, Request request) {
    f.clock.setInstant(databaseNow(f.dsl));
    var entitlement = f.owner.evaluate(request, CONTROLLED_COMPACT_TOKEN);
    return TenantCapacityAdmission.Evidence.parse(
        entitlement.canonicalBytes(), TenantCapacityAdmission.Owner.GAME_SESSION);
  }

  private static TenantCapacityAdmission.Request capacityRequest(Fixture f) {
    return capacityRequest(f, f.request());
  }

  private static TenantCapacityAdmission.Request capacityRequest(
      Fixture f, Request entitlementRequest) {
    var evidence = capacityEvidence(f, entitlementRequest);
    UUID requestId = entitlementRequest.requestId();
    return new TenantCapacityAdmission.Request(
            new TenantCapacityAdmission.Identity(f.tenantId, requestId, UUID.randomUUID()),
            UUID.randomUUID(),
            1,
            NAMESPACE,
            new TenantCapacityAdmission.PlayerContext(
                f.account.getAccountUuid(),
                f.tenantId,
                f.scope.playableStateNamespaceId(),
                f.scope.gameInstanceId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                f.scope.realmId(),
                requestId,
                f.scope.playableStateScope()),
            TenantCapacityAdmission.Operation.CAPACITY_CREATING,
            new TenantCapacityAdmission.Shape(0, 0, 0),
            new TenantCapacityAdmission.Shape(1, 0, 0),
            evidence,
            1L,
            null)
        .withDigest();
  }

  @Test
  void blockedAccountSourceReadIsCancelledWithinOwnerTransactionBudget() throws Exception {
    Fixture f = fixture(false);
    try (Connection blocker = f.dataSource.getConnection()) {
      blocker.setAutoCommit(false);
      try (var lock =
          blocker.prepareStatement(
              "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE")) {
        lock.setObject(1, f.account.getAccountUuid());
        lock.executeQuery().close();
        // No database-side lock/statement timeout is installed. The actual transaction-aware
        // jOOQ connection must propagate the owner's five-second JDBC query timeout.
        assertThatThrownBy(() -> f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .satisfies(failure -> {
              Throwable cause = failure;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(SQLException.class);
              assertThat(((SQLException) cause).getSQLState()).isEqualTo("57014");
            });
      } finally {
        blocker.rollback();
      }
    }
    // Cancellation rolls back the owner transaction and does not damage a later current read.
    assertThat(f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN).fields())
        .containsEntry("variant", "PLAYER_ADMISSION");
  }

  @Test
  void captureHoldsActualAccountWriterLockAndFailureBeforeCommitExposesNoValue() {
    Fixture f = fixture(false);
    AtomicBoolean competingWriterRefused = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Object snapshot = invocation.callRealMethod();
              try (Connection contender = f.dataSource.getConnection()) {
                contender.setAutoCommit(false);
                try (var statement = contender.createStatement()) {
                  statement.execute("SET LOCAL lock_timeout = '150ms'");
                  try (var select =
                      contender.prepareStatement(
                          "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE")) {
                    select.setObject(1, f.account.getAccountUuid());
                    try {
                      select.executeQuery().close();
                      throw new AssertionError(
                          "Account source lock did not exclude a competing writer");
                    } catch (SQLException expectedLockTimeout) {
                      assertThat(expectedLockTimeout.getSQLState()).isEqualTo("55P03");
                      competingWriterRefused.set(true);
                    }
                  } finally {
                    contender.rollback();
                  }
                }
              }
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                      throw new IllegalStateException("controlled final source commit refusal");
                    }
                  });
              return snapshot;
            })
        .when(f.demos)
        .readCurrent(f.tenantId);
    assertThatThrownBy(() -> f.owner.evaluate(f.request(), CONTROLLED_COMPACT_TOKEN))
        .hasMessageContaining("controlled final source commit refusal");
    assertThat(competingWriterRefused.get()).isTrue();
    assertThat(f.dsl.fetchCount(DSL.table("account_tenant_capacity_evaluations"))).isZero();
    var unlocked =
        f.transaction.execute(
            status -> f.accounts.findByAccountUuidForUpdate(f.account.getAccountUuid()));
    assertThat(unlocked).isPresent();
  }

  private Fixture fixture(boolean join) {
    return fixture(join, false);
  }

  private Fixture fixture(boolean join, boolean initializeCapacity) {
    return fixture(join, null, new org.jooq.impl.DefaultExecuteListener(), initializeCapacity);
  }

  private Fixture fixture(boolean join, Clock applicationClock) {
    return fixture(join, applicationClock, new org.jooq.impl.DefaultExecuteListener(), false);
  }

  private Fixture fixture(boolean join, Clock applicationClock, org.jooq.ExecuteListener listener) {
    return fixture(join, applicationClock, listener, false);
  }

  private Fixture fixture(
      boolean join,
      Clock applicationClock,
      org.jooq.ExecuteListener listener,
      boolean initializeCapacity) {
    var database = AccountPostgresIntegrationFixture.checkoutForkCurrentDatabase();
    databases.add(database);
    DriverManagerDataSource dataSource =
        database.dataSource(AccountPostgresIntegrationFixture.FORK_CURRENT_SCHEMA);
    DSLContext setupDsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    Instant baseTime = databaseNow(setupDsl).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    return new Fixture(dataSource, join, baseTime, applicationClock, listener, initializeCapacity);
  }

  private static Instant databaseNow(DSLContext dsl) {
    return AccountTenantCapacityRepository.time(
        dsl.fetchSingle("SELECT clock_timestamp() AS observed_at"), "observed_at");
  }

  /** Controlled protected-client double: no physical GS/World source provenance is claimed. */
  private static void controlledTarget(CanonicalGameplayAdmissionDecisionReadClient targets) {
    when(targets.resolvePublishedRealmAdmissionTarget(any()))
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          var selector =
              invocation.getArgument(
                  0, CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector.class);
          var target = mock(CanonicalGameplayAdmissionDecisionReadGrpcCodec.Target.class);
          when(target.targetNamespace()).thenReturn(selector.targetNamespace());
          when(target.canonicalTenantId()).thenReturn(selector.tenantId());
          when(target.tenantSlug()).thenReturn(selector.tenantSlug());
          when(target.worldSlug()).thenReturn(selector.worldSlug());
          when(target.realmId()).thenReturn(selector.realmId());
          when(target.realmSlug()).thenReturn(selector.realmSlug());
          when(target.playableStateNamespaceId()).thenReturn(selector.playableStateNamespaceId());
          when(target.playableStateScope()).thenReturn(selector.playableStateScope());
          when(target.canonicalGameInstanceId()).thenReturn(selector.gameInstanceId());
          when(target.catalogRevision()).thenReturn(selector.catalogRevision());
          when(target.pointerVersion()).thenReturn(selector.pointerVersion());
          when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
          when(target.ownerProofOutcome())
              .thenReturn(
                  CanonicalGameplayAdmissionDecisionReadGrpcCodec.OwnerProofOutcome.COMMITTED);
          UUID version = UUID.fromString("33333333-3333-4333-8333-333333333333");
          when(target.canonicalVersionId()).thenReturn(version);
          when(target.activeWorldEpoch()).thenReturn(5L);
          var strict =
              new CanonicalGameplayRosterOwnerReadEvidence.Request(
                  selector.readRequestId(),
                  selector.accountId(),
                  selector.targetNamespace(),
                  selector.tenantId(),
                  selector.worldSlug(),
                  selector.realmId(),
                  selector.realmSlug(),
                  selector.playableStateNamespaceId(),
                  selector.playableStateScope(),
                  selector.gameInstanceId(),
                  version,
                  selector.catalogRevision(),
                  selector.pointerVersion(),
                  5L);
          var resolved =
              mock(CanonicalGameplayAdmissionDecisionReadGrpcCodec.ResolvedPublishedTarget.class);
          when(resolved.selector()).thenReturn(selector);
          when(resolved.currentTarget()).thenReturn(target);
          when(resolved.strictSelector()).thenReturn(strict);
          var read =
              mock(CanonicalGameplayAdmissionDecisionReadGrpcCodec.PublishedRealmEvidence.class);
          when(read.selector()).thenReturn(strict);
          when(read.currentTarget()).thenReturn(target);
          var source = mock(CanonicalGameplayRosterOwnerReadEvidence.class);
          when(source.admissionPointerSnapshotDigest()).thenReturn("a".repeat(64));
          var policies = mock(PublishedRealmEntryPolicySetEvidence.class);
          when(policies.policySetDigest()).thenReturn("sha256:" + "b".repeat(64));
          when(source.publishedPolicySetEvidence()).thenReturn(policies);
          var ownerProof =
              mock(
                  net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof
                      .class);
          when(ownerProof.proofDigest()).thenReturn("sha256:" + "c".repeat(64));
          when(source.gameSessionOwnerProof()).thenReturn(ownerProof);
          when(read.sourceEvidence()).thenReturn(source);
          var world = mock(WorldCanonicalInstanceLifecycleEvidence.class);
          when(world.canonicalBytes())
              .thenReturn(
                  "controlled-complete-world-source"
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8));
          when(world.captureId())
              .thenReturn(UUID.fromString("44444444-4444-4444-8444-444444444444"));
          when(world.rowVersion()).thenReturn(2L);
          when(read.worldLifecycleEvidence()).thenReturn(world);
          when(targets.readPublishedRealmAdmissionOwner(strict))
              .thenAnswer(readCall -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return read;
              });
          return resolved;
        });
  }

  private static void controlledTarget(
      CanonicalGameplayAdmissionDecisionReadClient targets, boolean runOwnedFixture) {
    doAnswer(
            invocation -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              var selector =
                  invocation.getArgument(
                      0,
                      CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector.class);
              var target = mock(CanonicalGameplayAdmissionDecisionReadGrpcCodec.Target.class);
              when(target.targetNamespace()).thenReturn(selector.targetNamespace());
              when(target.canonicalTenantId()).thenReturn(selector.tenantId());
              when(target.tenantSlug()).thenReturn(selector.tenantSlug());
              when(target.worldSlug()).thenReturn(selector.worldSlug());
              when(target.realmId()).thenReturn(selector.realmId());
              when(target.realmSlug()).thenReturn(selector.realmSlug());
              when(target.playableStateNamespaceId())
                  .thenReturn(selector.playableStateNamespaceId());
              when(target.playableStateScope()).thenReturn(selector.playableStateScope());
              when(target.canonicalGameInstanceId()).thenReturn(selector.gameInstanceId());
              when(target.catalogRevision()).thenReturn(selector.catalogRevision());
              when(target.pointerVersion()).thenReturn(selector.pointerVersion());
              when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
              when(target.ownerProofOutcome())
                  .thenReturn(
                      CanonicalGameplayAdmissionDecisionReadGrpcCodec.OwnerProofOutcome.COMMITTED);
              UUID version = UUID.fromString("33333333-3333-4333-8333-333333333333");
              when(target.canonicalVersionId()).thenReturn(version);
              when(target.activeWorldEpoch()).thenReturn(5L);
              var strict =
                  new CanonicalGameplayRosterOwnerReadEvidence.Request(
                      selector.readRequestId(),
                      selector.accountId(),
                      selector.targetNamespace(),
                      selector.tenantId(),
                      selector.worldSlug(),
                      selector.realmId(),
                      selector.realmSlug(),
                      selector.playableStateNamespaceId(),
                      selector.playableStateScope(),
                      selector.gameInstanceId(),
                      version,
                      selector.catalogRevision(),
                      selector.pointerVersion(),
                      5L);
              var resolved =
                  mock(
                      CanonicalGameplayAdmissionDecisionReadGrpcCodec.ResolvedPublishedTarget
                          .class);
              when(resolved.selector()).thenReturn(selector);
              when(resolved.currentTarget()).thenReturn(target);
              when(resolved.strictSelector()).thenReturn(strict);
              var read =
                  mock(
                      CanonicalGameplayAdmissionDecisionReadGrpcCodec.PublishedRealmEvidence.class);
              when(read.selector()).thenReturn(strict);
              when(read.currentTarget()).thenReturn(target);
              var source = mock(CanonicalGameplayRosterOwnerReadEvidence.class);
              when(source.admissionPointerSnapshotDigest()).thenReturn("a".repeat(64));
              var policies = mock(PublishedRealmEntryPolicySetEvidence.class);
              when(policies.policySetDigest()).thenReturn("sha256:" + "b".repeat(64));
              when(source.publishedPolicySetEvidence()).thenReturn(policies);
              var ownerProof =
                  mock(
                      net.firedevops.firemud.common.world
                          .GameSessionCanonicalInitialAdmissionOwnerProof.class);
              when(ownerProof.proofDigest()).thenReturn("sha256:" + "c".repeat(64));
              when(source.gameSessionOwnerProof()).thenReturn(ownerProof);
              when(read.sourceEvidence()).thenReturn(source);
              var world = mock(WorldCanonicalInstanceLifecycleEvidence.class);
              when(world.canonicalBytes())
                  .thenReturn(
                      "controlled-complete-world-source"
                          .getBytes(java.nio.charset.StandardCharsets.UTF_8));
              when(world.captureId())
                  .thenReturn(UUID.fromString("44444444-4444-4444-8444-444444444444"));
              when(world.rowVersion()).thenReturn(2L);
              when(read.worldLifecycleEvidence()).thenReturn(world);
              if (runOwnedFixture) {
                when(read.isRunOwnedFixture()).thenReturn(true);
                when(read.sourceEvidence()).thenThrow(new IllegalStateException("fixture"));
                when(read.worldLifecycleEvidence()).thenThrow(new IllegalStateException("fixture"));
                var fixture =
                    mock(
                        net.firedevops.firemud.common.world
                            .CanonicalGameplayRunOwnedFixtureSourceEvidence.class);
                when(fixture.admissionPointerSnapshotDigest()).thenReturn("a".repeat(64));
                when(fixture.gameSessionOwnerProof()).thenReturn(ownerProof);
                when(fixture.fixturePolicySealEvidenceDigest())
                    .thenReturn("sha256:" + "d".repeat(64));
                when(read.fixtureSource()).thenReturn(fixture);
                var lifecycle =
                    mock(
                        net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence
                            .class);
                when(lifecycle.canonicalBytes())
                    .thenReturn(
                        "controlled-fixture-world-source"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                when(lifecycle.rowVersion()).thenReturn(3L);
                when(read.fixtureLifecycleEvidence()).thenReturn(lifecycle);
              }
              when(targets.readPublishedRealmAdmissionOwner(strict))
                  .thenAnswer(
                      readCall -> {
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .isFalse();
                        return read;
                      });
              return resolved;
            })
        .when(targets)
        .resolvePublishedRealmAdmissionTarget(any());
  }

  private static final class Fixture {
    private final DriverManagerDataSource dataSource;
    private final DSLContext dsl;
    private final MutableClock clock;
    private final TransactionTemplate transaction;
    private final AccountRepository accounts;
    private final AccountTenantMembershipRepository memberships;
    private final AccountDemoTenantEntitlementRepository demos;
    private final Account account;
    private final Instant baseTime;
    private final UUID tenantId = UUID.randomUUID();
    private final CanonicalJoinScopeV2 scope;
    private final AccountPlayerAdmissionEntitlementOwner owner;
    private final AccountTenantCapacityOwner capacityOwner;
    private final AccountRepository capacityAccounts;
    private boolean allowControlledClockCrossing;
    private final AtomicReference<java.util.function.Consumer<CommittedCandidateVerificationData>>
        onCapacitySourceRead = new AtomicReference<>();
    private final CanonicalGameplayAdmissionDecisionReadClient targets;

    private Fixture(
        DriverManagerDataSource dataSource,
        boolean join,
        Instant baseTime,
        Clock applicationClock,
        org.jooq.ExecuteListener listener,
        boolean initializeCapacity) {
      this.dataSource = dataSource;
      this.baseTime = baseTime;
      clock = new MutableClock(baseTime, ZoneOffset.UTC);
      dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
      dsl.configuration().set(new org.jooq.impl.DefaultExecuteListenerProvider(listener));
      var transactions =
          new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
              if (allowControlledClockCrossing && !definition.isReadOnly()) {
                var clockCrossing = new DefaultTransactionDefinition(definition);
                clockCrossing.setTimeout(25);
                super.doBegin(transaction, clockCrossing);
                return;
              }
              super.doBegin(transaction, definition);
            }
          };
      transaction = new TransactionTemplate(transactions);
      accounts = new AccountRepository(dsl);
      var tenants = new FreshTenantIdentityAssociationRepository(dsl, NAMESPACE);
      var pairs = new AccountMembershipPairAuthorityRepository(dsl);
      memberships = new AccountTenantMembershipRepository(dsl, accounts, tenants, pairs);
      var roles = new AccountTenantMembershipRoleSnapshotRepository(dsl);
      var generations = new AccountAuthorityGenerationRepository(dsl);
      var outbox = new AccountAuthorityOutboxRepository(dsl);
      var sources = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
      var billing = new AccountTenantEntitlementOutboxRepository(dsl);
      var tenantEvents =
          new AccountTenantAuthorityEventRepository(dsl, outbox, billing, tenants, generations);
      demos =
          spy(
              new AccountDemoTenantEntitlementRepository(
                  dsl, tenants, generations, billing, tenantEvents));
      var scopes =
          new AccountConnectScopeRepository(
              dsl,
              new AccountTenantIdentityResolver(
                  mock(ApprovedLegacyTenantAssociationRepository.class), NAMESPACE),
              tenants);
      var operations = new AccountJoinOperationRepository(dsl, scopes);
      var membershipProducer =
          new AccountMembershipAuthorityEventProducer(
              operations,
              accounts,
              pairs,
              memberships,
              roles,
              generations,
              outbox,
              sources,
              tenantEvents,
              demos);
      var terminal =
          new AccountCanonicalFirstJoinTerminalCoordinator(
              accounts,
              operations,
              memberships,
              roles,
              outbox,
              pairs,
              new AccountAuditOutboxRepository(dsl),
              membershipProducer);
      var snapshots =
          new AccountCanonicalRuntimeMembershipSnapshotRepository(
              accounts,
              generations,
              sources,
              tenantEvents,
              tenants,
              memberships,
              pairs,
              roles,
              outbox);
      Account input = new Account();
      String suffix = UUID.randomUUID().toString().replace("-", "");
      input.setUsername("player-" + suffix);
      input.setEmail("player-entitlement-" + suffix + "@example.test");
      input.setPasswordHash("controlled-password-hash");
      // Gameplay player roles belong to the canonical tenant membership.
      account = transaction.execute(status -> accounts.save(input));
      if (account == null) throw new IllegalStateException("Account insertion is absent");
      FreshTenantCreationEvidence tenantSource = tenantSource(tenantId);
      var provenance =
          new VerifiedTenantProvenance(
              null,
              TenantProvenanceKind.FRESH_GAME_DESIGN,
              tenantSource.operationId(),
              tenantSource.evidenceDigest());
      scope =
          new CanonicalJoinScopeV2(
              "scope-" + UUID.randomUUID(),
              account.getAccountUuid(),
              tenantId,
              UUID.randomUUID(),
              "tenant",
              "world",
              "production",
              UUID.randomUUID(),
              "SHARED",
              UUID.randomUUID(),
              7,
              3,
              baseTime.minusSeconds(20).toString(),
              baseTime.plusSeconds(120).toString());
      String joinRequestId = UUID.randomUUID().toString();
      String callerBinding = "controlled-join-caller";
      transaction.execute(status -> {
        tenants.importVerified(tenantSource);
        if (initializeCapacity) {
          var bootstrap = new AccountTenantCreationBootstrapOperationRepository(dsl);
          var claim =
              AccountTenantCreatorBootstrapIntegrationFixture.claimBootstrap(
                  bootstrap, account, tenantSource);
          bootstrap.complete(
              claim.requestId(), AccountTenantCreatorBootstrapIntegrationFixture.completion(claim));
          new AccountCapacityRefusalBudgetRepository(dsl).provision(tenantId, 1);
        }
        sources.initializeIssuerIfAbsent(ISSUER);
        generations.initializeTenantIfAbsent(tenantId);
        generations.initialize(
            AccountAuthorityGenerationRepository.AuthorityScope.membership(
                account.getAccountUuid(), tenantId));
        scopes.insertCanonical(account.getId(), scope, provenance);
        operations.insertCanonicalIntent(joinRequestId, scope, callerBinding);
        return null;
      });
      var entitlement =
          transaction.execute(status ->
              demos.provision(
                  new DemoTenantEntitlementRequest(
                      UUID.randomUUID(),
                      tenantId,
                      tenantSource.creationRequestId(),
                      tenantSource.requestDigest(),
                      null,
                      null,
                      null,
                      true,
                      true,
                      true,
                      true,
                      new DemoTenantEntitlementRequest.Quotas(3, 2, 4096)),
                  tenantSource));
      if (entitlement == null) throw new IllegalStateException("Demo source is absent");
      transaction.execute(status -> {
        operations.bindCanonicalPolicyEvidence(
            joinRequestId,
            scope,
            callerBinding,
            entitlement.allowPublicJoin(),
            entitlement.entitlementVersion());
        if (join) {
          terminal.commitCanonicalFirstJoin(scope, joinRequestId, callerBinding);
        } else {
          accounts.findByAccountUuidForUpdate(account.getAccountUuid()).orElseThrow();
          memberships.prepareFreshCreatorAbsence(account.getAccountUuid(), tenantId);
        }
        return null;
      });
      var issuances = mock(AccountGameplayDelegationIssuanceRepository.class);
      var callers = mock(AccountGameplayAdmissionCallerVerifier.class);
      var identity =
          new AccountGameplayDelegationPendingIdentity(
              UUID.randomUUID(),
              UUID.randomUUID(),
              account.getAccountUuid(),
              PEER,
              UUID.randomUUID(),
              mock(AccountGameplayCredentialRequestBinding.class),
              "a".repeat(64),
              UUID.randomUUID(),
              baseTime.minusSeconds(10).getEpochSecond(),
              baseTime.minusSeconds(10).getEpochSecond(),
              baseTime.plusSeconds(120).getEpochSecond());
      var candidate = mock(CommittedCandidateVerificationData.class);
      when(candidate.identity()).thenReturn(identity);
      when(candidate.authoritySnapshot())
          .thenReturn(
              new AccountAuthoritySnapshot(
                  account.getAccountUuid(), 1, 1, 1, 1, 1, 1, Optional.empty()));
      when(candidate.evidenceBundleReference()).thenReturn(mock(EvidenceBundleReference.class));
      when(candidate.signerCorrespondence())
          .thenReturn(mock(AuthenticatedSignerCorrespondence.class));
      when(candidate.tokenSha256()).thenReturn(controlledTokenDigest());
      when(candidate.signerKid()).thenReturn("controlled-kid");
      when(candidate.signerGeneration()).thenReturn("1");
      when(candidate.canonicalRegistryRecordSha256()).thenReturn("b".repeat(64));
      when(candidate.commitProofSha256()).thenReturn("c".repeat(64));
      when(candidate.envelopeKeyId()).thenReturn("controlled-key");
      when(candidate.envelopeSha256()).thenReturn("d".repeat(64));
      var caller = mock(VerifiedCaller.class);
      when(caller.identity()).thenReturn(identity);
      when(caller.currentCandidate()).thenReturn(candidate);
      when(callers.verifyPresentedCompactToken(CONTROLLED_COMPACT_TOKEN)).thenReturn(caller);
      when(issuances.readCurrentCommittedCandidateByJti(identity.tokenJti()))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isFalse();
            dsl.connection(connection ->
                assertThat(connection.getTransactionIsolation())
                    .isEqualTo(Connection.TRANSACTION_SERIALIZABLE));
            var onRead = onCapacitySourceRead.getAndSet(null);
            if (onRead != null) onRead.accept(candidate);
            return Optional.of(candidate);
          });
      capacityAccounts = spy(new AccountRepository(dsl));
      capacityOwner =
          new AccountTenantCapacityOwner(
              dsl,
              capacityAccounts,
              snapshots,
              transactionalIssuanceOwner(issuances, transactions),
              scopes,
              transactions,
              clock,
              NAMESPACE);
      targets = mock(CanonicalGameplayAdmissionDecisionReadClient.class);
      controlledTarget(targets);
      owner =
          new AccountPlayerAdmissionEntitlementOwner(
              dsl,
              accounts,
              callers,
              issuances,
              snapshots,
              scopes,
              mock(AccountHostingSubscriptionLifecycleRepository.class),
              mock(StripeHostingSubscriptionObserver.class),
              demos,
              tenantEvents,
              targets,
              transactions,
              applicationClock == null ? clock : applicationClock,
              NAMESPACE);
    }

    private Request request() {
      return new Request(
          new CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector(
              UUID.randomUUID(),
              account.getAccountUuid(),
              NAMESPACE,
              tenantId,
              scope.tenantSlug(),
              scope.worldSlug(),
              scope.realmId(),
              scope.realmSlug(),
              scope.playableStateNamespaceId(),
              scope.playableStateScope(),
              scope.gameInstanceId(),
              scope.catalogRevision(),
              scope.pointerVersion()),
          scope.connectScopeId(),
          PEER);
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;
    private final ZoneId zone;

    private MutableClock(Instant instant, ZoneId zone) {
      this(new AtomicReference<>(instant), zone);
    }

    private MutableClock(AtomicReference<Instant> current, ZoneId zone) {
      this.current = current;
      this.zone = zone;
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
      return zone.equals(newZone) ? this : new MutableClock(current, newZone);
    }

    @Override
    public Instant instant() {
      return current.get();
    }

    private void setInstant(Instant instant) {
      current.set(instant);
    }
  }

  private static FreshTenantCreationEvidence tenantSource(UUID tenantId) {
    UUID requestId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    String sourceKey = "w-" + UUID.randomUUID().toString().replace("-", "");
    String requestDigest =
        GameTenantCreationDigest.requestDigest(NAMESPACE, requestId, sourceKey, "World", null);
    return new FreshTenantCreationEvidence(
        1,
        NAMESPACE,
        requestId,
        operationId,
        requestDigest,
        tenantId,
        17,
        sourceKey,
        "NEW_GAME_ROW",
        GameTenantCreationDigest.evidenceDigest(
            NAMESPACE,
            requestId,
            operationId,
            requestDigest,
            tenantId,
            17,
            sourceKey,
            "NEW_GAME_ROW"));
  }
}
