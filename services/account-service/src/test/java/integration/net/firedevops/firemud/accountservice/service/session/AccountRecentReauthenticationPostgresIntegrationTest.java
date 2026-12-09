package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mkammerer.argon2.Argon2Factory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountEmailLoginChallenge;
import net.firedevops.firemud.accountservice.entity.AccountLifecycleState;
import net.firedevops.firemud.accountservice.mapper.AccountMapper;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.ScopeState;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountEmailLoginChallengeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJoinOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountLogoutAllOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountPasswordResetOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountSecurityStateOperationRepository;
import net.firedevops.firemud.accountservice.repository.RetainedSubscriptionEvidenceRepository;
import net.firedevops.firemud.accountservice.service.AccountPasswordResetDraftSourceChangeRepository;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationService.Disposition;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mapstruct.factory.Mappers;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Actual primary authentication, Account repositories, policy sources and evidence use PostgreSQL.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountRecentReauthenticationPostgresIntegrationTest {
  @TempDir static Path keyRoot;

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final String PASSWORD = "test-only-recent-reauth-password";
  private static final String OTP = "test-only-recent-reauth-otp";
  private static final Instant BASE = Instant.parse("2026-11-01T00:00:00Z");

  @Test
  void actualPasswordProducerPersistsExactImmutableAccountOperationAndPolicyEvidence() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID operationId = UUID.randomUUID();
    var request = c.request(account, UUID.randomUUID(), operationId, PASSWORD);

    var evidence = c.service.reauthenticate(request);
    Record row = c.evidenceRow(evidence.evidenceId());
    String payload =
        new String(
            row.get("request_payload", byte[].class), java.nio.charset.StandardCharsets.UTF_8);

    assertThat(evidence.accountId()).isEqualTo(account.getAccountUuid());
    assertThat(evidence.creationOperationId()).isEqualTo(operationId);
    assertThat(evidence.identitySourceNumericId()).isEqualTo(account.getId());
    assertThat(evidence.accountAuthorityGeneration()).isPositive();
    assertThat(evidence.accountAuthoritySourceVersion()).isPositive();
    assertThat(evidence.issuanceFence()).isPositive();
    assertThat(evidence.issuanceFenceSourceVersion()).isPositive();
    assertThat(evidence.platformPolicyVersion()).isEqualTo(1L);
    assertThat(evidence.deploymentPolicyVersion()).isEqualTo(1L);
    assertThat(evidence.recentAgeSeconds()).isEqualTo(300L);
    assertThat(evidence.maxClockSkewSeconds()).isEqualTo(30L);
    assertThat(payload).contains(account.getAccountUuid().toString(), evidence.purpose());
    assertThat(payload).doesNotContain(PASSWORD, account.getEmail());
    assertThat(request.toString()).doesNotContain(PASSWORD, account.getEmail());
    assertThat(row.get("request_digest", String.class)).isEqualTo(evidence.requestDigest());
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1L);
  }

  @Test
  void postgresMicrosecondTimestampReadbackPreservesOriginalAndExactReplay() {
    Context c = context();
    Account account = c.account("PASSWORD");
    Instant sourceInstant = BASE.plusNanos(123_456_789L);
    Instant persistedInstant = sourceInstant.truncatedTo(ChronoUnit.MICROS);
    c.clock.set(sourceInstant);
    var request = c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD);

    var original = c.service.reauthenticate(request);
    Record row = c.evidenceRow(original.evidenceId());
    var replay = c.service.reauthenticate(request);

    assertThat(original.issuedAt()).isEqualTo(persistedInstant);
    assertThat(row.get("issued_at", java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(persistedInstant);
    assertThat(replay.evidenceId()).isEqualTo(original.evidenceId());
    assertThat(replay.issuedAt()).isEqualTo(persistedInstant);
  }

  @Test
  void typedBillingBindingRoundTripsJavaFractionGroupsThroughPostgres() {
    Context c = context();
    installBillingPolicy(c);
    Account account = c.account("PASSWORD");
    var actors = controlledBillingActors(c, account);
    Instant beforeIssuance = billingDatabaseTime(c);
    Instant expirySecond = beforeIssuance.plusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
    for (Instant expiry :
        List.of(expirySecond.plusNanos(123_400_000), expirySecond.plusNanos(100_000_000))) {
      UUID requestId = UUID.randomUUID();
      UUID authorizationId = UUID.randomUUID();
      var binding =
          new AccountRecentReauthenticationEvidence.BillingContext(
              account.getAccountUuid(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              "sha256:" + "d".repeat(64),
              3L,
              expiry,
              authorizationId,
              0L,
              AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.PRE_ROW_RENEWAL);
      var request =
          new AccountRecentReauthenticationService.Request(
              requestId,
              account.getAccountUuid(),
              AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
              authorizationId,
              binding,
              account.getEmail(),
              PASSWORD);

      var fenceCallbacks = new ArrayList<AccountRecentReauthenticationEvidence>();
      var original =
          c.service.reauthenticateAndBindBilling(
              request, actors, "controlled-bearer", policy -> {}, fenceCallbacks::add);
      Record row = c.evidenceRow(original.evidenceId());
      var replay =
          c.service.reauthenticateAndBindBilling(
              request, actors, "controlled-bearer", policy -> {}, fenceCallbacks::add);
      assertThat(fenceCallbacks)
          .extracting(AccountRecentReauthenticationEvidence::evidenceId)
          .containsExactly(original.evidenceId(), original.evidenceId());
      assertThat(fenceCallbacks)
          .allSatisfy(evidence -> {
            assertThat(evidence.accountId()).isEqualTo(binding.accountId());
            assertThat(evidence.purpose())
                .isEqualTo(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
            assertThat(evidence.creationOperationId()).isEqualTo(authorizationId);
            assertThat(evidence.billingContext()).isEqualTo(binding);
          });

      assertThat(original.issuedAt()).isAfterOrEqualTo(beforeIssuance).isBefore(expiry);
      assertThat(original.billingContext()).isEqualTo(binding);
      assertThat(row.get("account_uuid", UUID.class)).isEqualTo(binding.accountId());
      assertThat(row.get("purpose", String.class))
          .isEqualTo(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
      assertThat(row.get("creation_operation_id", UUID.class)).isEqualTo(authorizationId);
      assertThat(row.get("billing_context_subscription_id", UUID.class))
          .isEqualTo(binding.subscriptionId());
      assertThat(row.get("billing_context_original_request_id", UUID.class))
          .isEqualTo(binding.originalRequestId());
      assertThat(row.get("billing_context_authorization_request_id", UUID.class))
          .isEqualTo(binding.authorizationRequestId());
      assertThat(
              row.get("billing_context_invoice_expires_at", java.time.OffsetDateTime.class)
                  .toInstant())
          .isEqualTo(expiry);
      assertThat(row.get("billing_context_digest", String.class)).isEqualTo(binding.digest());
      assertThat(row.get("request_digest", String.class)).isEqualTo(original.requestDigest());
      assertThat(replay.evidenceId()).isEqualTo(original.evidenceId());
      assertThat(replay.billingContext()).isEqualTo(binding);
    }
  }

  @Test
  void nonV4RequestAndCreationIdsAreAcceptedForPersistedAccountIdentity() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID requestId = new UUID(1L, 1L);
    UUID operationId = new UUID(2L, 2L);
    assertThat(requestId.version()).isNotEqualTo(4);
    assertThat(operationId.version()).isNotEqualTo(4);
    var request = c.request(account, requestId, operationId, PASSWORD);

    var original = c.service.reauthenticate(request);
    var replay = c.service.reauthenticate(request);

    assertThat(original.requestId()).isEqualTo(requestId);
    assertThat(original.creationOperationId()).isEqualTo(operationId);
    assertThat(replay.evidenceId()).isEqualTo(original.evidenceId());
  }

  @Test
  void missingCurrentPolicyFailsBeforeValidOtpIsConsumedOrEvidenceIsRetained() {
    Context c = context(false);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_draft_authorization_source_locks "
                    + "WHERE source_key LIKE 'RECENT_REAUTH_POLICY:%'"))
        .isZero();
    Account account = c.account("EMAIL_OTP");
    AccountEmailLoginChallenge challenge = c.challenge(account);
    var request = c.request(account, UUID.randomUUID(), UUID.randomUUID(), OTP);

    assertThatThrownBy(() -> c.service.reauthenticate(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Current Account reauthentication policy is unavailable");

    assertThat(c.challenges.findByAccountId(account.getId())).contains(challenge);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence")).isZero();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void currentPolicyResolutionReturnsExactSortedValuesFromBothCurrentPointers() {
    Context c = context();
    c.tx(() -> {
      c.dsl.execute(
          "INSERT INTO account_recent_reauthentication_policy_values "
              + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
              + "VALUES ('DEPLOYMENT', 2, 100, 10)");
      c.dsl.execute(
          "UPDATE account_recent_reauthentication_policy_current SET policy_version = 2 "
              + "WHERE policy_scope = 'DEPLOYMENT'");
      return null;
    });

    var resolved =
        c.tx(() ->
            new AccountRecentReauthenticationPolicyRepository(c.dsl)
                .resolveCurrentSourcesForGameCreation());
    var effective = resolved.effectivePolicy();
    assertThat(effective.platformVersion()).isEqualTo(1L);
    assertThat(effective.deploymentVersion()).isEqualTo(2L);
    assertThat(effective.recentAgeSeconds()).isEqualTo(100L);
    assertThat(effective.maxClockSkewSeconds()).isEqualTo(10L);
    assertThat(resolved.sources())
        .extracting(SourceEvidence::key)
        .containsExactly(
            "RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/DEPLOYMENT",
            "RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/PLATFORM");
    assertThatThrownBy(() -> resolved.sources().clear())
        .isInstanceOf(UnsupportedOperationException.class);

    for (String policyScope : List.of("DEPLOYMENT", "PLATFORM")) {
      Record current =
          Objects.requireNonNull(
              c.dsl.fetchOne(
                  "SELECT value.policy_version, value.recent_age_seconds, "
                      + "value.max_clock_skew_seconds "
                      + "FROM account_recent_reauthentication_policy_current current "
                      + "JOIN account_recent_reauthentication_policy_values value "
                      + "ON value.policy_scope = current.policy_scope "
                      + "AND value.policy_version = current.policy_version "
                      + "WHERE current.policy_scope = ?",
                  policyScope));
      String sourceScope = AccountRecentReauthenticationPolicy.PURPOSE + "/" + policyScope;
      SourceEvidence source =
          resolved.sources().stream()
              .filter(candidate -> candidate.scopeId().equals(sourceScope))
              .findFirst()
              .orElseThrow();
      long version = current.get("policy_version", Long.class);
      long age = current.get("recent_age_seconds", Long.class);
      long skew = current.get("max_clock_skew_seconds", Long.class);
      String expectedValue =
          "account-recent-reauthentication-policy-source/v1\n"
              + "owner=ACCOUNT\n"
              + "purpose=SELF_SERVICE_GAME_CREATION\n"
              + "scope="
              + sourceScope
              + "\nversion="
              + version
              + "\nrecentAgeSeconds="
              + age
              + "\nmaxClockSkewSeconds="
              + skew
              + "\n";

      assertThat(source.sourceVersion()).isEqualTo(Long.toString(version));
      assertThat(source.generation()).isNull();
      assertThat(source.checkpointStream()).isNull();
      assertThat(source.checkpointSequence()).isNull();
      assertThat(new String(source.evidence(), java.nio.charset.StandardCharsets.UTF_8))
          .isEqualTo(expectedValue);
    }

    assertThat(
            c.count(
                "SELECT count(*) FROM account_draft_authorization_source_locks "
                    + "WHERE source_key IN ("
                    + "'RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/DEPLOYMENT', "
                    + "'RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/PLATFORM')"))
        .isEqualTo(2L);
  }

  @Test
  void originalTenantCreationIntentRetryReturnsSameBytesWithoutConsumingReauthentication() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    UUID intentRequestId = UUID.randomUUID();
    var request =
        intentRequest(
            account,
            intentRequestId,
            creationOperationId,
            UUID.randomUUID(),
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);

    var original = c.tx(() -> repository.claim(request));
    String originalXmin =
        Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT xmin::text AS xmin FROM account_tenant_creation_original_intents "
                        + "WHERE request_id = ?",
                    intentRequestId))
            .get("xmin", String.class);
    var retry = c.tx(() -> repository.claim(request));

    assertThat(retry.requestPayload()).containsExactly(original.requestPayload());
    assertThat(retry.requestDigest()).isEqualTo(original.requestDigest());
    assertThat(retry.gameDesignRequestDigest()).isEqualTo(original.gameDesignRequestDigest());
    assertThat(retry.createdAt()).isEqualTo(original.createdAt());
    assertThat(
            Objects.requireNonNull(
                    c.dsl.fetchOne(
                        "SELECT xmin::text AS xmin FROM account_tenant_creation_original_intents "
                            + "WHERE request_id = ?",
                        intentRequestId))
                .get("xmin", String.class))
        .isEqualTo(originalXmin);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_tenant_creation_original_intents "
                    + "WHERE request_id = ?",
                intentRequestId))
        .isEqualTo(1L);
    assertThat(original.requestId()).isNotEqualTo(evidence.requestId());
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void changedTenantCreationConsentAccountAndGameDesignInputConflictOnOriginalRequestId() {
    Context c = context();
    Account account = c.account("PASSWORD");
    Account otherAccount = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    UUID intentRequestId = UUID.randomUUID();
    var original =
        intentRequest(
            account,
            intentRequestId,
            creationOperationId,
            UUID.randomUUID(),
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);
    c.tx(() -> repository.claim(original));

    var changedRequests =
        List.of(
            changeIntent(
                original,
                otherAccount.getAccountUuid(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                UUID.randomUUID(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                "other-game",
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                "another-source-key",
                original.name(),
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                "Changed game name",
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                "A changed description",
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                UUID.randomUUID(),
                original.consentOperationId(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                original.creatorPartyId(),
                UUID.randomUUID(),
                original.consentStatementVersion()),
            changeIntent(
                original,
                original.initiatingAccountId(),
                original.gameDesignCreationRequestId(),
                original.targetNamespace(),
                original.sourceGameTenantKey(),
                original.name(),
                original.description(),
                original.creatorPartyId(),
                original.consentOperationId(),
                original.consentStatementVersion() + 1));

    for (var changed : changedRequests) {
      assertThatThrownBy(() -> c.tx(() -> repository.claim(changed)))
          .isInstanceOf(AccountTenantCreationIntentRepository.IntentConflictException.class);
    }
    assertThat(
            c.count(
                "SELECT count(*) FROM account_tenant_creation_original_intents "
                    + "WHERE request_id = ?",
                intentRequestId))
        .isEqualTo(1L);
  }

  @Test
  void falseTenantCreationConsentIsRejectedWithoutChangingOriginalOrReauthenticationState() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    UUID intentRequestId = UUID.randomUUID();
    var original =
        intentRequest(
            account,
            intentRequestId,
            creationOperationId,
            UUID.randomUUID(),
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);
    c.tx(() -> repository.claim(original));
    Record originalIntent =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT to_jsonb(intent)::text AS retained, intent.xmin::text AS xmin "
                    + "FROM account_tenant_creation_original_intents intent WHERE request_id = ?",
                intentRequestId));
    Record originalEvidence = c.evidenceRow(evidence.evidenceId());
    long originalConsumptionCount =
        c.count(
            "SELECT count(*) FROM account_recent_reauthentication_consumptions "
                + "WHERE evidence_id = ?",
            evidence.evidenceId());
    assertThat(originalConsumptionCount).isZero();
    var falseConsent =
        new AccountTenantCreationIntentRepository.Request(
            original.requestId(),
            original.creationOperationId(),
            original.gameDesignCreationRequestId(),
            original.initiatingAccountId(),
            original.targetNamespace(),
            original.sourceGameTenantKey(),
            original.name(),
            original.description(),
            original.recentReauthenticationEvidenceId(),
            original.creatorPartyId(),
            original.consentOperationId(),
            original.consentStatementVersion(),
            false);

    assertThatThrownBy(() -> c.tx(() -> repository.claim(falseConsent)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Tenant-creation consent must be affirmative");

    assertThat(
            c.dsl.fetchOne(
                "SELECT to_jsonb(intent)::text AS retained, intent.xmin::text AS xmin "
                    + "FROM account_tenant_creation_original_intents intent WHERE request_id = ?",
                intentRequestId))
        .isEqualTo(originalIntent);
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(originalEvidence);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_recent_reauthentication_consumptions "
                    + "WHERE evidence_id = ?",
                evidence.evidenceId()))
        .isEqualTo(originalConsumptionCount);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_tenant_creation_original_intents "
                    + "WHERE request_id = ?",
                intentRequestId))
        .isEqualTo(1L);
  }

  @Test
  void originalIntentSqlGuardRejectsWrongAccountOperationAndConsumedReauthentication() {
    Context c = context();
    Account account = c.account("PASSWORD");
    Account otherAccount = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    var validShape =
        intentRequest(
            account,
            UUID.randomUUID(),
            creationOperationId,
            UUID.randomUUID(),
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);
    var wrongAccount =
        changeIntent(
            validShape,
            otherAccount.getAccountUuid(),
            validShape.gameDesignCreationRequestId(),
            validShape.targetNamespace(),
            validShape.sourceGameTenantKey(),
            validShape.name(),
            validShape.description(),
            validShape.creatorPartyId(),
            validShape.consentOperationId(),
            validShape.consentStatementVersion());
    assertThatThrownBy(() -> c.tx(() -> repository.claim(wrongAccount)))
        .isInstanceOf(DataAccessException.class);

    var wrongOperation =
        new AccountTenantCreationIntentRepository.Request(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            account.getAccountUuid(),
            "test-game",
            "source-game-tenant",
            "Test game",
            null,
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            true);
    assertThatThrownBy(() -> c.tx(() -> repository.claim(wrongOperation)))
        .isInstanceOf(DataAccessException.class);

    Account consumedAccount = c.account("PASSWORD");
    UUID consumedReauthenticationRequestId = UUID.randomUUID();
    UUID consumedOperationId = UUID.randomUUID();
    var consumedEvidence =
        c.service.reauthenticate(
            c.request(
                consumedAccount, consumedReauthenticationRequestId, consumedOperationId, PASSWORD));
    c.consume(
        consumedEvidence,
        consumedAccount.getAccountUuid(),
        consumedEvidence.purpose(),
        consumedEvidence.creationOperationId());
    var consumedIntent =
        intentRequest(
            consumedAccount,
            UUID.randomUUID(),
            consumedOperationId,
            UUID.randomUUID(),
            consumedEvidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);
    assertThatThrownBy(() -> c.tx(() -> repository.claim(consumedIntent)))
        .isInstanceOf(DataAccessException.class);

    assertThat(c.count("SELECT count(*) FROM account_tenant_creation_original_intents")).isZero();
  }

  @Test
  void originalTenantCreationIntentRejectsSqlMutationDeletionTruncationAndDigestCorruption() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    UUID intentRequestId = UUID.randomUUID();
    c.tx(() ->
        repository.claim(
            intentRequest(
                account,
                intentRequestId,
                creationOperationId,
                UUID.randomUUID(),
                evidence.evidenceId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                1)));
    Record original =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_tenant_creation_original_intents WHERE request_id = ?",
                intentRequestId));

    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_tenant_creation_original_intents SET name = ? "
                        + "WHERE request_id = ?",
                    "Changed game name",
                    intentRequestId)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_tenant_creation_original_intents SET request_digest = ? "
                        + "WHERE request_id = ?",
                    "sha256:" + "0".repeat(64),
                    intentRequestId)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "DELETE FROM account_tenant_creation_original_intents WHERE request_id = ?",
                    intentRequestId)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () -> c.tx(() -> c.dsl.execute("TRUNCATE account_tenant_creation_original_intents")))
        .isInstanceOf(DataAccessException.class);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_tenant_creation_original_intents WHERE request_id = ?",
                    intentRequestId)))
        .isEqualTo(original);
  }

  @Test
  void concurrentExactTenantCreationIntentClaimsReturnOneOriginalRow() throws Exception {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID creationOperationId = UUID.randomUUID();
    var evidence =
        c.service.reauthenticate(
            c.request(account, reauthenticationRequestId, creationOperationId, PASSWORD));
    var repository = new AccountTenantCreationIntentRepository(c.dsl, c.evidenceRepository);
    UUID intentRequestId = UUID.randomUUID();
    var request =
        intentRequest(
            account,
            intentRequestId,
            creationOperationId,
            UUID.randomUUID(),
            evidence.evidenceId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(() ->
              c.tx(() -> {
                ready.countDown();
                awaitLatch(start);
                return repository.claim(request);
              }));
      var second =
          executor.submit(() ->
              c.tx(() -> {
                ready.countDown();
                awaitLatch(start);
                return repository.claim(request);
              }));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      var firstResult = first.get(10, TimeUnit.SECONDS);
      var secondResult = second.get(10, TimeUnit.SECONDS);

      assertThat(secondResult.requestDigest()).isEqualTo(firstResult.requestDigest());
      assertThat(secondResult.createdAt()).isEqualTo(firstResult.createdAt());
      assertThat(secondResult.requestPayload()).containsExactly(firstResult.requestPayload());
      assertThat(c.count("SELECT count(*) FROM account_tenant_creation_original_intents"))
          .isEqualTo(1L);
      assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
          .isZero();
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void currentPolicyPointerWriterUsesOnlyItsExactSourceLock() throws Exception {
    Context c = context();
    String platformKey = "RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/PLATFORM";
    var sourceLockHeld = new CountDownLatch(1);
    var releaseSourceLock = new CountDownLatch(1);
    var executor = Executors.newSingleThreadExecutor();
    try {
      var sourceLockHolder =
          executor.submit(() ->
              c.tx(() -> {
                c.dsl.fetchOne(
                    "SELECT account_control_ui_hold_required_sources(ARRAY[?]::TEXT[])",
                    platformKey);
                sourceLockHeld.countDown();
                awaitLatch(releaseSourceLock);
                return null;
              }));
      assertThat(sourceLockHeld.await(5, TimeUnit.SECONDS)).isTrue();

      c.tx(() -> {
        c.dsl.execute(
            "INSERT INTO account_recent_reauthentication_policy_values "
                + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
                + "VALUES ('DEPLOYMENT', 2, 100, 10)");
        c.dsl.execute(
            "UPDATE account_recent_reauthentication_policy_current SET policy_version = 2 "
                + "WHERE policy_scope = 'DEPLOYMENT'");
        return null;
      });

      assertThatThrownBy(() ->
              c.tx(() -> {
                c.dsl.execute(
                    "INSERT INTO account_recent_reauthentication_policy_values "
                        + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
                        + "VALUES ('PLATFORM', 2, 240, 20)");
                c.dsl.execute(
                    "UPDATE account_recent_reauthentication_policy_current "
                        + "SET policy_version = 2 WHERE policy_scope = 'PLATFORM'");
                return null;
              }))
          .isInstanceOf(DataAccessException.class);
      assertThat(
              Objects.requireNonNull(
                      c.dsl.fetchOne(
                          "SELECT policy_version FROM account_recent_reauthentication_policy_current "
                              + "WHERE policy_scope = 'PLATFORM'"))
                  .get("policy_version", Long.class))
          .isEqualTo(1L);

      releaseSourceLock.countDown();
      sourceLockHolder.get(10, TimeUnit.SECONDS);

      c.tx(() -> {
        c.dsl.execute(
            "INSERT INTO account_recent_reauthentication_policy_values "
                + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
                + "VALUES ('PLATFORM', 2, 240, 20)");
        c.dsl.execute(
            "UPDATE account_recent_reauthentication_policy_current SET policy_version = 2 "
                + "WHERE policy_scope = 'PLATFORM'");
        return null;
      });
      assertThat(
              c.count(
                  "SELECT count(*) FROM account_recent_reauthentication_policy_current "
                      + "WHERE policy_version = 2"))
          .isEqualTo(2L);
    } finally {
      releaseSourceLock.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void forwardSourceOrderingMigrationSeedsOnlyCurrentPointersAndPreservesRetainedBytes() {
    Context c = contextBeforePolicySourceOrdering();
    Account account = c.account("PASSWORD");
    UUID evidenceId = insertEvidenceWithoutMac(c, account, UUID.randomUUID(), UUID.randomUUID());
    var evidence = readHistoricalEvidence(c, evidenceId);
    // This predecessor schema has the original consumption contract, without billing columns.
    c.tx(() ->
        new AccountRecentReauthenticationRepository(c.dsl)
            .insertConsumption(evidence, c.clock.instant()));
    Record originalEvidence = c.evidenceRow(evidence.evidenceId());
    Record originalConsumption =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_consumptions WHERE evidence_id = ?",
                evidence.evidenceId()));
    Record originalPlatformValue =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_policy_values "
                    + "WHERE policy_scope = 'PLATFORM' AND policy_version = 1"));
    Record originalDeploymentValue =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_policy_values "
                    + "WHERE policy_scope = 'DEPLOYMENT' AND policy_version = 1"));
    Record originalPlatformCurrent =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_policy_current "
                    + "WHERE policy_scope = 'PLATFORM'"));
    Record originalDeploymentCurrent =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_policy_current "
                    + "WHERE policy_scope = 'DEPLOYMENT'"));

    c.migrateToLatest();

    assertHistoricalEvidence(c, evidence.evidenceId(), originalEvidence);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_recent_reauthentication_consumptions "
                        + "WHERE evidence_id = ?",
                    evidence.evidenceId())))
        .isEqualTo(originalConsumption);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_recent_reauthentication_policy_values "
                        + "WHERE policy_scope = 'PLATFORM' AND policy_version = 1")))
        .isEqualTo(originalPlatformValue);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_recent_reauthentication_policy_values "
                        + "WHERE policy_scope = 'DEPLOYMENT' AND policy_version = 1")))
        .isEqualTo(originalDeploymentValue);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_recent_reauthentication_policy_current "
                        + "WHERE policy_scope = 'PLATFORM'")))
        .isEqualTo(originalPlatformCurrent);
    assertThat(
            Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT * FROM account_recent_reauthentication_policy_current "
                        + "WHERE policy_scope = 'DEPLOYMENT'")))
        .isEqualTo(originalDeploymentCurrent);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_draft_authorization_source_locks "
                    + "WHERE source_key LIKE 'RECENT_REAUTH_POLICY:%'"))
        .isEqualTo(2L);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_recent_reauthentication_policy_current "
                    + "WHERE policy_scope IN ('PLATFORM', 'DEPLOYMENT')"))
        .isEqualTo(2L);
  }

  @Test
  void exactOtpRequestReplayReturnsOriginalEvidenceWithoutSecondAuthenticationOrOtpUse() {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    AccountEmailLoginChallenge challenge = c.challenge(account);
    var request = c.request(account, UUID.randomUUID(), UUID.randomUUID(), OTP);

    var first = c.service.reauthenticate(request);
    assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
    var replay = c.service.reauthenticate(request);

    assertThat(replay.evidenceId()).isEqualTo(first.evidenceId());
    assertThat(replay.issuedAt()).isEqualTo(first.issuedAt());
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1L);
    assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
    assertThat(challenge.getCodeHash()).isNotBlank();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(1L);
  }

  @Test
  void knownPublicIdsCannotRecoverEvidenceWithWrongEmailOrSecret() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID requestId = UUID.randomUUID(), operationId = UUID.randomUUID();
    var original = c.service.reauthenticate(c.request(account, requestId, operationId, PASSWORD));
    Record retained = c.evidenceRow(original.evidenceId());
    assertThatThrownBy(() ->
            c.service.reauthenticate(c.request(account, requestId, operationId, "wrong-secret")))
        .isInstanceOf(AuthenticationException.class);
    assertThatThrownBy(() ->
            c.service.reauthenticate(
                new AccountRecentReauthenticationService.Request(
                    requestId,
                    account.getAccountUuid(),
                    AccountRecentReauthenticationPolicy.PURPOSE,
                    operationId,
                    "different@example.test",
                    PASSWORD)))
        .isInstanceOf(AuthenticationException.class);
    var exact =
        c.service.reauthenticate(
            new AccountRecentReauthenticationService.Request(
                requestId,
                account.getAccountUuid(),
                AccountRecentReauthenticationPolicy.PURPOSE,
                operationId,
                account.getEmail().toUpperCase(java.util.Locale.ROOT),
                PASSWORD));
    assertThat(exact.evidenceId()).isEqualTo(original.evidenceId());
    assertThat(exact.issuedAt()).isEqualTo(original.issuedAt());
    assertThat(c.evidenceRow(original.evidenceId())).isEqualTo(retained);
    Record proof =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_replay_credentials WHERE evidence_id = ?",
                original.evidenceId()));
    assertThat(proof.get("key_id", String.class)).isEqualTo("mac1");
    assertThat(proof.get("credential_mac", String.class))
        .matches("[0-9a-f]{64}")
        .doesNotContain(PASSWORD, account.getEmail());
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(1);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void replayBudgetPersistsAcrossFailuresAndSuccessfulRetryWithoutRenewingOtpEvidence() {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    c.challenge(account);
    UUID requestId = UUID.randomUUID(), operationId = UUID.randomUUID();
    var request = c.request(account, requestId, operationId, OTP);
    var original = c.service.reauthenticate(request);
    Record retained = c.evidenceRow(original.evidenceId());
    Record proof =
        c.dsl.fetchOne("SELECT * FROM account_recent_reauthentication_replay_credentials");
    for (int failure = 1; failure <= 5; failure++) {
      assertThatThrownBy(
              () -> c.service.reauthenticate(c.request(account, requestId, operationId, "wrong")))
          .isInstanceOf(AuthenticationException.class);
      assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
          .isEqualTo(failure);
      if (failure < 5) {
        c.clock.set(BASE.plusSeconds(failure * 100L));
        var replay = c.service.reauthenticate(request);
        assertThat(replay.evidenceId()).isEqualTo(original.evidenceId());
        assertThat(replay.issuedAt()).isEqualTo(original.issuedAt());
        assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
            .isEqualTo(failure);
      }
    }
    // Even the exact original credential cannot recover after exhaustion; no new OTP is consumed.
    AccountEmailLoginChallenge replacement = c.challenge(account);
    for (int retry = 0; retry < 3; retry++) {
      assertThatThrownBy(() -> c.service.reauthenticate(request))
          .isInstanceOf(AuthenticationException.class);
    }
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isEqualTo(5L);
    assertThat(c.evidenceRow(original.evidenceId())).isEqualTo(retained);
    assertThat(c.dsl.fetchOne("SELECT * FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(proof);
    assertThat(c.challenges.findByAccountId(account.getId())).contains(replacement);
  }

  @Test
  void concurrentCredentialGuessesSerializeAndCommitOnlyFiveFailures() throws Exception {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    c.challenge(account);
    UUID requestId = UUID.randomUUID(), operationId = UUID.randomUUID();
    var original = c.service.reauthenticate(c.request(account, requestId, operationId, OTP));
    Record retained = c.evidenceRow(original.evidenceId());
    var executor = Executors.newFixedThreadPool(4);
    var start = new CountDownLatch(1);
    var attempts = new ArrayList<java.util.concurrent.Future<?>>();
    try {
      for (int i = 0; i < 12; i++) {
        attempts.add(
            executor.submit(() -> {
              awaitLatch(start);
              assertThatThrownBy(() ->
                      c.service.reauthenticate(c.request(account, requestId, operationId, "wrong")))
                  .isInstanceOf(AuthenticationException.class);
            }));
      }
      start.countDown();
      for (var attempt : attempts) attempt.get(10, TimeUnit.SECONDS);
    } finally {
      start.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isEqualTo(5L);
    assertThat(c.evidenceRow(original.evidenceId())).isEqualTo(retained);
    assertThatThrownBy(
            () -> c.service.reauthenticate(c.request(account, requestId, operationId, OTP)))
        .isInstanceOf(AuthenticationException.class);
  }

  @Test
  void replayFailureHistoryRejectsResetGapsTupleSubstitutionAndExcessAndSupportsRollback() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var original =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    String insert =
        "INSERT INTO account_recent_reauthentication_replay_failures"
            + " (evidence_id, request_id, account_uuid, purpose, creation_operation_id, failure_number)"
            + " VALUES (?, ?, ?, ?, ?, ?)";
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    insert,
                    original.evidenceId(),
                    original.requestId(),
                    original.accountId(),
                    original.purpose(),
                    original.creationOperationId(),
                    2)))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    insert,
                    original.evidenceId(),
                    UUID.randomUUID(),
                    original.accountId(),
                    original.purpose(),
                    original.creationOperationId(),
                    1)))
        .isInstanceOf(DataAccessException.class);
    c.transaction.executeWithoutResult(status -> {
      c.dsl.execute(
          insert,
          original.evidenceId(),
          original.requestId(),
          original.accountId(),
          original.purpose(),
          original.creationOperationId(),
          1);
      status.setRollbackOnly();
    });
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isZero();
    for (int failure = 1; failure <= 5; failure++) {
      int number = failure;
      c.tx(() ->
          c.dsl.execute(
              insert,
              original.evidenceId(),
              original.requestId(),
              original.accountId(),
              original.purpose(),
              original.creationOperationId(),
              number));
    }
    for (String mutation :
        java.util.List.of(
            "UPDATE account_recent_reauthentication_replay_failures SET failure_number = 1",
            "DELETE FROM account_recent_reauthentication_replay_failures",
            "TRUNCATE account_recent_reauthentication_replay_failures")) {
      assertThatThrownBy(() -> c.tx(() -> c.dsl.execute(mutation)))
          .isInstanceOf(DataAccessException.class);
    }
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    insert,
                    original.evidenceId(),
                    original.requestId(),
                    original.accountId(),
                    original.purpose(),
                    original.creationOperationId(),
                    6)))
        .isInstanceOf(DataAccessException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isEqualTo(5L);
  }

  @Test
  void replayUsesOriginalMacKeyThroughSupportedOverlapAndDeniesWithdrawal() {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    c.challenge(account);
    var request = c.request(account, UUID.randomUUID(), UUID.randomUUID(), OTP);
    var original = c.service.reauthenticate(request);
    writeCustody(
        c.custody.resolve("request-mac"),
        "active mac2 "
            + encodedKey(31)
            + "\nretiring mac1 "
            + BASE.plusSeconds(3600).toEpochMilli()
            + " "
            + encodedKey(29));
    var replay = c.service.reauthenticate(request);
    assertThat(replay.evidenceId()).isEqualTo(original.evidenceId());
    assertThat(replay.issuedAt()).isEqualTo(original.issuedAt());
    writeCustody(c.custody.resolve("request-mac"), "active mac2 " + encodedKey(31));
    assertThatThrownBy(() -> c.service.reauthenticate(request))
        .isInstanceOf(IllegalStateException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(1);
    assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
  }

  @Test
  void migrationPreservesHistoricalEvidenceWithoutGrantingReplayOrAllowingBackfill() {
    Context c = contextWithHistoricalEvidenceSchema();
    Account account = c.account("PASSWORD");
    UUID requestId = UUID.randomUUID(), operationId = UUID.randomUUID();
    UUID evidenceId = insertEvidenceWithoutMac(c, account, requestId, operationId);
    Record original = c.evidenceRow(evidenceId);
    Flyway.configure()
        .dataSource(c.source)
        .schemas(c.source.getSchema())
        .defaultSchema(c.source.getSchema())
        .placeholders(Map.of("serviceSchema", c.source.getSchema()))
        .locations("classpath:db/migration")
        .load()
        .migrate();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isZero();
    assertHistoricalEvidence(c, evidenceId, original);
    assertThatThrownBy(
            () -> c.service.reauthenticate(c.request(account, requestId, operationId, PASSWORD)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "INSERT INTO account_recent_reauthentication_replay_credentials"
                        + " (evidence_id, request_id, account_uuid, purpose, creation_operation_id, key_id, credential_mac)"
                        + " VALUES (?, ?, ?, 'SELF_SERVICE_GAME_CREATION', ?, 'mac1', ?)",
                    evidenceId,
                    requestId,
                    account.getAccountUuid(),
                    operationId,
                    "a".repeat(64))))
        .isInstanceOf(DataAccessException.class);
    assertHistoricalEvidence(c, evidenceId, original);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isZero();
  }

  @Test
  void firstInvoiceFenceMigrationPreservesUnboundBillingEvidenceWithoutAuthorizingIt() {
    Context c = contextAtVersion(true, MigrationVersion.fromVersion("1042"));
    installBillingPolicy(c);
    Account account = c.account("PASSWORD");
    UUID requestId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    String purpose = AccountRecentReauthenticationPolicy.BILLING_PURPOSE;
    UUID evidenceId =
        c.tx(() -> {
          UUID id = insertEvidenceWithoutMac(c, account, requestId, operationId, purpose);
          c.dsl.execute(
              "INSERT INTO account_recent_reauthentication_replay_credentials"
                  + " (evidence_id, request_id, account_uuid, purpose, creation_operation_id, key_id, credential_mac)"
                  + " VALUES (?, ?, ?, ?, ?, 'mac1', ?)",
              id,
              requestId,
              account.getAccountUuid(),
              purpose,
              operationId,
              "a".repeat(64));
          return id;
        });
    Record original = c.evidenceRow(evidenceId);
    String xmin = c.evidenceXmin(evidenceId);
    String credentialRead =
        "SELECT to_jsonb(credential)::text AS image"
            + " FROM account_recent_reauthentication_replay_credentials credential"
            + " WHERE evidence_id = ?";
    String replayCredential =
        c.dsl.fetchSingle(credentialRead, evidenceId).get("image", String.class);
    assertThat(replayCredential).isNotNull();
    c.migrateToLatest();
    Record billingContextGuard =
        c.dsl.fetchSingle(
            "SELECT convalidated, pg_get_constraintdef(oid) AS definition FROM pg_constraint "
                + "WHERE conrelid = 'account_recent_reauthentication_evidence'::regclass "
                + "AND conname = ?",
            "account_recent_reauthentication_billing_context_non_nil_ids");
    assertThat(billingContextGuard.get("convalidated", Boolean.class)).isFalse();
    assertThat(billingContextGuard.get("definition", String.class))
        .contains("billing_context_digest IS NULL")
        .contains("billing_context_subscription_id")
        .contains("billing_context_original_request_id")
        .contains("billing_context_authorization_request_id");
    assertThat(c.dsl.fetchSingle(credentialRead, evidenceId).get("image", String.class))
        .isEqualTo(replayCredential);
    assertHistoricalEvidence(c, evidenceId, original);
    var repository = new AccountRecentReauthenticationRepository(c.dsl);
    var retained = c.tx(() -> repository.findByRequest(requestId).orElseThrow());
    assertThat(retained.evidenceId()).isEqualTo(evidenceId);
    assertThat(retained.billingContext()).isNull();

    var binding =
        new AccountRecentReauthenticationEvidence.BillingContext(
            account.getAccountUuid(),
            UUID.randomUUID(),
            operationId,
            "sha256:" + "d".repeat(64),
            1L,
            BASE.plusSeconds(60),
            operationId,
            0L,
            AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.INITIAL_CONFIRMATION);
    var changed =
        new AccountRecentReauthenticationService.Request(
            requestId,
            account.getAccountUuid(),
            purpose,
            operationId,
            binding,
            account.getEmail(),
            PASSWORD);
    var actors = controlledBillingActors(c, account);
    assertThatThrownBy(() ->
            c.service.reauthenticateAndBindBilling(
                changed,
                actors,
                "controlled-bearer",
                policy -> {},
                ignored -> {
                  throw new AssertionError("Changed legacy binding must not reach invoice fence");
                }))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertHistoricalEvidence(c, evidenceId, original);
    assertThat(c.evidenceXmin(evidenceId)).isEqualTo(xmin);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence")).isOne();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
    assertThat(c.count("SELECT count(*) FROM subscription_first_invoice_operation_fences"))
        .isZero();
  }

  @Test
  void forwardBudgetMigrationPreservesPreviouslyCommittedProofAndStartsWithNoFailures() {
    Context c = contextAtVersion(true, MigrationVersion.fromVersion("1018.1"));
    Account account = c.account("PASSWORD");
    UUID requestId = UUID.randomUUID(), operationId = UUID.randomUUID();
    UUID evidenceId =
        c.tx(() -> {
          UUID id = insertEvidenceWithoutMac(c, account, requestId, operationId);
          c.dsl.execute(
              "INSERT INTO account_recent_reauthentication_replay_credentials"
                  + " (evidence_id, request_id, account_uuid, purpose, creation_operation_id, key_id, credential_mac)"
                  + " VALUES (?, ?, ?, 'SELF_SERVICE_GAME_CREATION', ?, 'mac1', ?)",
              id,
              requestId,
              account.getAccountUuid(),
              operationId,
              "a".repeat(64));
          return id;
        });
    Record original = c.evidenceRow(evidenceId);
    Record proof =
        c.dsl.fetchOne("SELECT * FROM account_recent_reauthentication_replay_credentials");
    Flyway.configure()
        .dataSource(c.source)
        .schemas(c.source.getSchema())
        .defaultSchema(c.source.getSchema())
        .placeholders(Map.of("serviceSchema", c.source.getSchema()))
        .locations("classpath:db/migration")
        .load()
        .migrate();
    assertHistoricalEvidence(c, evidenceId, original);
    assertThat(c.dsl.fetchOne("SELECT * FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(proof);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isZero();
    assertThatThrownBy(
            () -> c.service.reauthenticate(c.request(account, requestId, operationId, PASSWORD)))
        .isInstanceOf(AuthenticationException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isEqualTo(1L);
    assertHistoricalEvidence(c, evidenceId, original);
    assertThat(c.dsl.fetchOne("SELECT * FROM account_recent_reauthentication_replay_credentials"))
        .isEqualTo(proof);
  }

  @Test
  void newEvidenceCannotCommitWithoutAtomicReplayProof() {
    Context c = context();
    Account account = c.account("PASSWORD");
    assertThatThrownBy(
            () -> insertEvidenceWithoutMac(c, account, UUID.randomUUID(), UUID.randomUUID()))
        .rootCause()
        .isInstanceOfSatisfying(
            java.sql.SQLException.class,
            failure -> assertThat(failure.getSQLState()).isEqualTo("23514"));
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence")).isZero();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isZero();
  }

  @Test
  void changedAccountPurposeOrCreationOperationConflictsBeforeNewAuthentication() {
    Context c = context();
    Account account = c.account("PASSWORD");
    Account other = c.account("PASSWORD");
    UUID requestId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    var original = c.request(account, requestId, operationId, PASSWORD);
    c.service.reauthenticate(original);

    assertThatThrownBy(() ->
            c.service.reauthenticate(c.request(other, requestId, operationId, "not-the-secret")))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThatThrownBy(() ->
            c.service.reauthenticate(
                new AccountRecentReauthenticationService.Request(
                    requestId,
                    account.getAccountUuid(),
                    "ACCOUNT_SECURITY_CHANGE",
                    operationId,
                    account.getEmail(),
                    "not-the-secret")))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThatThrownBy(() ->
            c.service.reauthenticate(
                c.request(account, requestId, UUID.randomUUID(), "not-the-secret")))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isZero();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1L);
  }

  @Test
  void failedOwnerCommitRollsBackExactOtpConsumptionAndDoesNotReturnEvidence() {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    AccountEmailLoginChallenge challenge = c.challenge(account);
    var request = c.request(account, UUID.randomUUID(), UUID.randomUUID(), OTP);
    c.dsl.execute(
        "CREATE FUNCTION reject_recent_reauthentication_commit() RETURNS trigger "
            + "LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test commit failure'; END $$");
    c.dsl.execute(
        "CREATE CONSTRAINT TRIGGER reject_recent_reauthentication_commit "
            + "AFTER INSERT ON account_recent_reauthentication_evidence "
            + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW "
            + "EXECUTE FUNCTION reject_recent_reauthentication_commit()");

    assertThatThrownBy(() -> c.service.reauthenticate(request))
        .isInstanceOf(RuntimeException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence")).isZero();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_credentials"))
        .isZero();
    assertThat(c.challenges.findByAccountId(account.getId())).contains(challenge);
  }

  @Test
  void accountAuthorityAdvanceAndCurrentLockedLifecycleInvalidateUnconsumedEvidence() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var generationEvidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    ScopeState before =
        c.tx(() -> c.generations.read(AuthorityScope.account(account.getAccountUuid())));

    c.tx(() -> {
      account.setEmailVerified(true);
      c.accounts.save(account);
      return null;
    });
    ScopeState after =
        c.tx(() -> c.generations.read(AuthorityScope.account(account.getAccountUuid())));
    assertThat(after.generation()).isGreaterThan(before.generation());
    assertThatThrownBy(() ->
            c.consume(
                generationEvidence,
                account.getAccountUuid(),
                generationEvidence.purpose(),
                generationEvidence.creationOperationId()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();

    Account lifecycleAccount = c.account("PASSWORD");
    var lifecycleEvidence =
        c.service.reauthenticate(
            c.request(lifecycleAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    // This fixture changes only the persisted current lifecycle to isolate the AccountRepository
    // current-state denial. It does not claim the separate security-lock transition producer.
    c.transaction.executeWithoutResult(status -> {
      c.dsl.execute("SET LOCAL session_replication_role = 'replica'");
      c.dsl.execute(
          "UPDATE accounts SET lifecycle_state = 'security_locked' WHERE account_uuid = ?",
          lifecycleAccount.getAccountUuid());
    });
    assertThatThrownBy(() ->
            c.consume(
                lifecycleEvidence,
                lifecycleAccount.getAccountUuid(),
                lifecycleEvidence.purpose(),
                lifecycleEvidence.creationOperationId()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void exactExpiryFutureSkewAndPolicyVersionAdvanceFailClosed() {
    Context c = context();
    Account exactDeadlineAccount = c.account("PASSWORD");
    c.clock.set(BASE);
    var exactDeadline =
        c.service.reauthenticate(
            c.request(exactDeadlineAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    c.clock.set(BASE.plusSeconds(270));
    assertThatThrownBy(() ->
            c.consume(
                exactDeadline,
                exactDeadlineAccount.getAccountUuid(),
                exactDeadline.purpose(),
                exactDeadline.creationOperationId()))
        .isInstanceOf(IllegalStateException.class);

    Account futureAccount = c.account("PASSWORD");
    c.clock.set(BASE.plusSeconds(30));
    var atMaximumSkew =
        c.service.reauthenticate(
            c.request(futureAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    c.clock.set(BASE);
    var accepted =
        c.consume(
            atMaximumSkew,
            futureAccount.getAccountUuid(),
            atMaximumSkew.purpose(),
            atMaximumSkew.creationOperationId());
    assertThat(accepted.disposition()).isEqualTo(Disposition.CONSUMED);

    Account beyondSkewAccount = c.account("PASSWORD");
    c.clock.set(BASE.plusSeconds(31));
    var beyondSkew =
        c.service.reauthenticate(
            c.request(beyondSkewAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    c.clock.set(BASE);
    assertThatThrownBy(() ->
            c.consume(
                beyondSkew,
                beyondSkewAccount.getAccountUuid(),
                beyondSkew.purpose(),
                beyondSkew.creationOperationId()))
        .isInstanceOf(IllegalStateException.class);

    Account policyAccount = c.account("PASSWORD");
    c.clock.set(BASE);
    var priorPolicy =
        c.service.reauthenticate(
            c.request(policyAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    c.tx(() -> {
      c.dsl.execute(
          "INSERT INTO account_recent_reauthentication_policy_values "
              + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
              + "VALUES ('DEPLOYMENT', 2, 100, 10)");
      c.dsl.execute(
          "UPDATE account_recent_reauthentication_policy_current SET policy_version = 2 "
              + "WHERE policy_scope = 'DEPLOYMENT'");
      return null;
    });
    assertThatThrownBy(() ->
            c.consume(
                priorPolicy,
                policyAccount.getAccountUuid(),
                priorPolicy.purpose(),
                priorPolicy.creationOperationId()))
        .isInstanceOf(IllegalStateException.class);
    var currentPolicy =
        c.service.reauthenticate(
            c.request(policyAccount, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    assertThat(currentPolicy.deploymentPolicyVersion()).isEqualTo(2L);
    assertThat(currentPolicy.recentAgeSeconds()).isEqualTo(100L);
    assertThat(currentPolicy.maxClockSkewSeconds()).isEqualTo(10L);
  }

  @Test
  void consumeIsImmutableAndConcurrentExactRetryCannotConsumeForAnotherOperation()
      throws Exception {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    var locked = c.evidenceRow(evidence.evidenceId());
    var enteredFirst = new CountDownLatch(1);
    var releaseFirst = new CountDownLatch(1);
    var secondEntered = new CountDownLatch(1);
    var firstPid = new AtomicInteger();
    var secondPid = new AtomicInteger();
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(() ->
              c.transaction.execute(status -> {
                firstPid.set(c.pid());
                var result =
                    c.service.validateAndConsumeLocked(
                        evidence,
                        account.getAccountUuid(),
                        evidence.purpose(),
                        evidence.creationOperationId());
                enteredFirst.countDown();
                awaitLatch(releaseFirst);
                return result.disposition();
              }));
      awaitLatch(enteredFirst);
      var second =
          executor.submit(() ->
              c.transaction.execute(status -> {
                secondPid.set(c.pid());
                secondEntered.countDown();
                return c.service
                    .validateAndConsumeLocked(
                        evidence,
                        account.getAccountUuid(),
                        evidence.purpose(),
                        evidence.creationOperationId())
                    .disposition();
              }));
      awaitLatch(secondEntered);
      awaitBlocked(c, secondPid.get(), firstPid.get());
      releaseFirst.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(Disposition.CONSUMED);
      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(Disposition.EXACT_REPLAY);
    } finally {
      releaseFirst.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isEqualTo(1L);
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(locked);
    assertThatThrownBy(() ->
            c.consume(evidence, account.getAccountUuid(), evidence.purpose(), UUID.randomUUID()))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
  }

  @Test
  void pendingCreationValidationReadsCurrentExactEvidenceWithoutConsumption() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    Record original = c.evidenceRow(evidence.evidenceId());

    assertThat(c.validatePending(evidence)).usingRecursiveComparison().isEqualTo(evidence);
    assertThat(c.validatePending(evidence)).usingRecursiveComparison().isEqualTo(evidence);
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(original);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();

    assertThatThrownBy(() ->
            c.tx(() ->
                c.service.validatePendingCreationLocked(
                    evidence,
                    UUID.randomUUID(),
                    evidence.purpose(),
                    evidence.creationOperationId())))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.service.validatePendingCreationLocked(
                    evidence,
                    evidence.accountId(),
                    "ACCOUNT_SECURITY_CHANGE",
                    evidence.creationOperationId())))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.service.validatePendingCreationLocked(
                    evidence, evidence.accountId(), evidence.purpose(), UUID.randomUUID())))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(original);
  }

  @Test
  void concurrentExactBillingReplaysReturnTheSingleOriginalEvidence() throws Exception {
    Context c = contextAtVersion(true, MigrationVersion.LATEST, true);
    Account account = c.account("EMAIL_OTP");
    c.challenge(account);
    installBillingPolicy(c);
    var actors = controlledBillingActors(c, account);
    UUID authorizationId = UUID.randomUUID();
    var binding =
        new AccountRecentReauthenticationEvidence.BillingContext(
            account.getAccountUuid(),
            UUID.randomUUID(),
            authorizationId,
            "sha256:" + "d".repeat(64),
            3L,
            billingDatabaseTime(c).plusSeconds(600),
            authorizationId,
            0L,
            AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.INITIAL_CONFIRMATION);
    var request =
        new AccountRecentReauthenticationService.Request(
            UUID.randomUUID(),
            account.getAccountUuid(),
            AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
            authorizationId,
            binding,
            account.getEmail(),
            OTP);
    var freshBindingCalls = new AtomicInteger();
    var original =
        c.service.reauthenticateAndBindBilling(
            request,
            actors,
            "controlled-bearer",
            policy -> {},
            evidence -> {
              freshBindingCalls.incrementAndGet();
              assertThat(evidence.billingContext()).isEqualTo(binding);
              assertThat(evidence.issuedAt()).isBefore(binding.invoiceExpiresAt());
            });
    assertThat(freshBindingCalls.get()).isOne();
    var replayPolicyChecks = new ThreadLocal<AtomicInteger>();
    org.mockito.Mockito.doAnswer(
            call -> {
              var checks = replayPolicyChecks.get();
              if (checks != null) checks.incrementAndGet();
              return call.callRealMethod();
            })
        .when(c.policies())
        .resolveCurrentForPurpose(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    java.util.function.Function<AccountControlUiActorService, AccountRecentReauthenticationEvidence>
        verifyExactReplay =
            workerActors -> {
              var checks = new AtomicInteger();
              replayPolicyChecks.set(checks);
              try {
                var replay =
                    c.service.reauthenticateAndBindBilling(
                        request,
                        workerActors,
                        "controlled-bearer",
                        policy -> {
                          throw new AssertionError("Exact replay used the fresh issuance path");
                        },
                        evidence -> {});
                assertThat(checks.get())
                    .as("current billing policy checks in this replay")
                    .isPositive();
                return replay;
              } finally {
                replayPolicyChecks.remove();
              }
            };
    assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
    Record retained = c.evidenceRow(original.evidenceId());
    // The row's creation transaction proves it was not rewritten, without
    // exposing the replay credential material in assertion output.
    String replayCredentialVersionQuery =
        "SELECT xmin::text FROM account_recent_reauthentication_replay_credentials"
            + " WHERE evidence_id = ?";
    String credentialVersion =
        c.dsl.fetchSingle(replayCredentialVersionQuery, original.evidenceId()).get(0, String.class);
    var executor = Executors.newFixedThreadPool(2);
    var firstPid = new AtomicInteger();
    var secondPid = new AtomicInteger();
    var firstActors = controlledBillingActors(c, account, () -> firstPid.set(c.pid()));
    var secondActors = controlledBillingActors(c, account, () -> secondPid.set(c.pid()));
    try {
      var replays =
          c.tx(() -> {
            int holderPid = c.pid();
            // The first replay takes the Account lock before waiting for the request lock.
            // The second must queue behind that first replay's Account lock.
            c.evidenceRepository.lockRequest(original.requestId());
            var first =
                java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> verifyExactReplay.apply(firstActors), executor);
            var second =
                java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> verifyExactReplay.apply(secondActors), executor);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean exactWaitsObserved = false;
            while (!exactWaitsObserved && System.nanoTime() < deadline) {
              if (first.isDone() || second.isDone()) {
                if (first.isDone()) first.join();
                if (second.isDone()) second.join();
                throw new AssertionError(
                    "Billing replay returned before the request lock released");
              }
              if (firstPid.get() > 0 && secondPid.get() > 0) {
                exactWaitsObserved =
                    billingReplayWaitsByLock(c, holderPid, firstPid.get(), secondPid.get())
                        || billingReplayWaitsByLock(c, holderPid, secondPid.get(), firstPid.get());
              }
              if (!exactWaitsObserved) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
              }
            }
            assertThat(exactWaitsObserved)
                .as(
                    "the lead waits for the request lock and the follower waits for the Account"
                        + " row")
                .isTrue();
            try (var probe = c.source().getConnection()) {
              assertThatThrownBy(() ->
                      DSL.using(probe)
                          .fetchOne(
                              "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE NOWAIT",
                              account.getAccountUuid()))
                  .isInstanceOfSatisfying(
                      DataAccessException.class,
                      failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
            } catch (java.sql.SQLException failure) {
              throw new AssertionError("Account row lock probe could not connect", failure);
            }
            return List.of(first, second);
          });
      for (var replay : replays) {
        assertThat(replay.get(10, TimeUnit.SECONDS)).usingRecursiveComparison().isEqualTo(original);
      }
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(c.evidenceRow(original.evidenceId())).isEqualTo(retained);
    assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
    assertThat(
            c.dsl
                .fetchSingle(replayCredentialVersionQuery, original.evidenceId())
                .get(0, String.class))
        .isEqualTo(credentialVersion);
    assertThat(
            c.count(
                "SELECT count(*) FROM account_recent_reauthentication_consumptions"
                    + " WHERE evidence_id = ?",
                original.evidenceId()))
        .isZero();
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
        .isEqualTo(1L);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_replay_failures"))
        .isZero();
  }

  @Test
  void competingFreshOtpBillingRequestsRetainOnlyTheWinnerProof() throws Exception {
    Context c = context();
    Account account = c.account("EMAIL_OTP");
    AccountEmailLoginChallenge challenge = c.challenge(account);
    installBillingPolicy(c);
    c.clock.set(BASE);
    Instant beforeIssuance = billingDatabaseTime(c);
    Instant invoiceExpiry = beforeIssuance.plusSeconds(60);
    var primaryAuthentication =
        (AccountServiceImpl)
            org.springframework.test.util.ReflectionTestUtils.getField(
                c.service, "primaryAuthentication");
    var observedPrimaryAuthentication = org.mockito.Mockito.spy(primaryAuthentication);
    org.springframework.test.util.ReflectionTestUtils.setField(
        c.service, "primaryAuthentication", observedPrimaryAuthentication);
    var successfulOtpPreverifications = new CountDownLatch(2);
    org.mockito.Mockito.doAnswer(
            call -> {
              Object verification = call.callRealMethod();
              assertThat(
                      org.springframework.test.util.ReflectionTestUtils.getField(
                          verification, "otpAccepted"))
                  .isEqualTo(true);
              successfulOtpPreverifications.countDown();
              awaitLatch(successfulOtpPreverifications);
              return verification;
            })
        .when(observedPrimaryAuthentication)
        .preverifyBillingPrimaryCredential(account.getAccountUuid(), account.getEmail(), OTP);
    var actors = controlledBillingActors(c, account);
    UUID subscriptionId = UUID.randomUUID();
    UUID firstRequestId = UUID.randomUUID();
    UUID firstOperationId = UUID.randomUUID();
    UUID secondRequestId = UUID.randomUUID();
    UUID secondOperationId = UUID.randomUUID();
    assertThat(firstRequestId).isNotEqualTo(secondRequestId);
    assertThat(firstOperationId).isNotEqualTo(secondOperationId);
    var firstBinding =
        billingContext(account, subscriptionId, firstOperationId, firstOperationId, invoiceExpiry);
    var secondBinding =
        billingContext(
            account, subscriptionId, secondOperationId, secondOperationId, invoiceExpiry);
    var firstRequest = billingRequest(account, firstRequestId, firstOperationId, firstBinding);
    var secondRequest = billingRequest(account, secondRequestId, secondOperationId, secondBinding);
    var boundEvidence =
        new java.util.concurrent.ConcurrentHashMap<UUID, AccountRecentReauthenticationEvidence>();
    java.util.function.BiFunction<
            AccountRecentReauthenticationService.Request, UUID, BillingAttempt>
        submitBilling =
            (request, requestId) -> {
              try {
                return new BillingAttempt(
                    c.service.reauthenticateAndBindBilling(
                        request,
                        actors,
                        "controlled-bearer",
                        policy -> {},
                        retained -> boundEvidence.put(requestId, retained)),
                    null);
              } catch (RuntimeException failure) {
                return new BillingAttempt(null, failure);
              }
            };
    var executor = Executors.newFixedThreadPool(2);
    try {
      var firstWorker = executor.submit(() -> submitBilling.apply(firstRequest, firstRequestId));
      var secondWorker = executor.submit(() -> submitBilling.apply(secondRequest, secondRequestId));
      BillingAttempt first = firstWorker.get(10, TimeUnit.SECONDS);
      BillingAttempt second = secondWorker.get(10, TimeUnit.SECONDS);
      List<BillingAttempt> winners =
          List.of(first, second).stream().filter(attempt -> attempt.evidence() != null).toList();
      List<BillingAttempt> losers =
          List.of(first, second).stream().filter(attempt -> attempt.failure() != null).toList();
      assertThat(winners).hasSize(1);
      assertThat(losers).hasSize(1);
      assertThat(losers.getFirst().failure())
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Account billing email challenge changed before retention");
      assertThat(successfulOtpPreverifications.getCount()).isZero();

      var winner = winners.getFirst().evidence();
      assertThat(winner.accountId()).isEqualTo(account.getAccountUuid());
      assertThat(winner.purpose()).isEqualTo(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
      assertThat(winner.issuedAt()).isBetween(beforeIssuance, billingDatabaseTime(c));
      assertThat(winner.issuedAt()).isBefore(invoiceExpiry);
      assertThat(winner.billingContext()).isIn(firstBinding, secondBinding);
      UUID winningRequestId = winner.requestId();
      UUID losingRequestId =
          winningRequestId.equals(firstRequestId) ? secondRequestId : firstRequestId;
      UUID losingOperationId =
          winningRequestId.equals(firstRequestId) ? secondOperationId : firstOperationId;
      var winningBinding = winningRequestId.equals(firstRequestId) ? firstBinding : secondBinding;
      assertThat(boundEvidence).containsOnlyKeys(winningRequestId);
      var callbackEvidence = boundEvidence.get(winningRequestId);
      assertThat(callbackEvidence.evidenceId()).isEqualTo(winner.evidenceId());
      assertThat(callbackEvidence.billingContext()).isEqualTo(winningBinding);
      var retainedWinner =
          c.tx(() -> c.evidenceRepository.findByRequest(winningRequestId)).orElseThrow();
      assertThat(retainedWinner).usingRecursiveComparison().isEqualTo(winner);
      assertThat(c.tx(() -> c.evidenceRepository.findByRequest(losingRequestId))).isEmpty();
      assertThat(c.tx(() -> c.evidenceRepository.findByCreationOperation(losingOperationId)))
          .isEmpty();
      assertThat(c.challenges.findByAccountId(account.getId())).isEmpty();
      assertThat(challenge.getCodeHash()).isNotBlank();
      assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_evidence"))
          .isEqualTo(1L);
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void billingEvidenceBoundaryRejectsGameCreationPurposeWithoutConsumption() {
    Context c = context();
    Account account = c.account("PASSWORD");
    UUID operationId = UUID.randomUUID();
    var gameCreationEvidence =
        c.service.reauthenticate(c.request(account, UUID.randomUUID(), operationId, PASSWORD));
    Record original = c.evidenceRow(gameCreationEvidence.evidenceId());

    assertThat(gameCreationEvidence.purpose())
        .isEqualTo(AccountRecentReauthenticationPolicy.PURPOSE);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.service.requireCurrentBillingEvidenceLocked(
                    gameCreationEvidence.evidenceId(), account.getAccountUuid(), operationId)))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);

    assertThat(c.evidenceRow(gameCreationEvidence.evidenceId())).isEqualTo(original);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void pendingCreationRechecksActualAccountAuthorityAfterEarlierSuccessfulValidation() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    assertThat(c.validatePending(evidence)).usingRecursiveComparison().isEqualTo(evidence);
    ScopeState before =
        c.tx(() -> c.generations.read(AuthorityScope.account(account.getAccountUuid())));

    c.tx(() -> {
      account.setEmailVerified(true);
      return c.accounts.save(account);
    });
    ScopeState after =
        c.tx(() -> c.generations.read(AuthorityScope.account(account.getAccountUuid())));

    assertThat(after.generation()).isGreaterThan(before.generation());
    assertThatThrownBy(() -> c.validatePending(evidence))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Account recent-reauthentication authority is unavailable");
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void pendingCreationRechecksCurrentPolicyAfterEarlierSuccessfulValidation() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    assertThat(c.validatePending(evidence)).usingRecursiveComparison().isEqualTo(evidence);

    c.tx(() -> {
      c.dsl.execute(
          "INSERT INTO account_recent_reauthentication_policy_values "
              + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
              + "VALUES ('DEPLOYMENT', 2, 100, 10)");
      return c.dsl.execute(
          "UPDATE account_recent_reauthentication_policy_current SET policy_version = 2 "
              + "WHERE policy_scope = 'DEPLOYMENT'");
    });

    assertThatThrownBy(() -> c.validatePending(evidence))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Account recent-reauthentication authority is unavailable");
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void pendingCreationRechecksAgeAfterEarlierSuccessfulValidation() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    assertThat(c.validatePending(evidence)).usingRecursiveComparison().isEqualTo(evidence);

    c.clock.set(BASE.plusSeconds(270));

    assertThatThrownBy(() -> c.validatePending(evidence))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Account recent-reauthentication authority is unavailable");
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isZero();
  }

  @Test
  void pendingCreationRefusesConsumedEvidenceWhileFinalResultRecoveryRetainsExactReplay() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    var consumed =
        c.consume(
            evidence, evidence.accountId(), evidence.purpose(), evidence.creationOperationId());
    Record original = c.evidenceRow(evidence.evidenceId());
    Record originalConsumption =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_consumptions WHERE evidence_id = ?",
                evidence.evidenceId()));
    assertThat(consumed.disposition()).isEqualTo(Disposition.CONSUMED);
    assertThatThrownBy(() -> c.validatePending(evidence))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Account recent-reauthentication authority is unavailable");

    c.clock.set(BASE.plusSeconds(270));
    var replay =
        c.consume(
            evidence, evidence.accountId(), evidence.purpose(), evidence.creationOperationId());
    assertThat(replay.disposition()).isEqualTo(Disposition.EXACT_REPLAY);
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(original);
    assertThat(
            c.dsl.fetchOne(
                "SELECT * FROM account_recent_reauthentication_consumptions WHERE evidence_id = ?",
                evidence.evidenceId()))
        .isEqualTo(originalConsumption);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isEqualTo(1L);
  }

  @Test
  void retainedEvidenceAndConsumptionRejectSqlMutation() {
    Context c = context();
    Account account = c.account("PASSWORD");
    var evidence =
        c.service.reauthenticate(
            c.request(account, UUID.randomUUID(), UUID.randomUUID(), PASSWORD));
    Record original = c.evidenceRow(evidence.evidenceId());

    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_recent_reauthentication_evidence "
                        + "SET issued_at = clock_timestamp() WHERE evidence_id = ?",
                    evidence.evidenceId())))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "DELETE FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
                    evidence.evidenceId())))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () -> c.tx(() -> c.dsl.execute("TRUNCATE account_recent_reauthentication_evidence")))
        .isInstanceOf(DataAccessException.class);
    assertThat(c.evidenceRow(evidence.evidenceId())).isEqualTo(original);

    c.consume(
        evidence, account.getAccountUuid(), evidence.purpose(), evidence.creationOperationId());
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "UPDATE account_recent_reauthentication_consumptions "
                        + "SET consumed_at = clock_timestamp() WHERE evidence_id = ?",
                    evidence.evidenceId())))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "DELETE FROM account_recent_reauthentication_consumptions WHERE evidence_id = ?",
                    evidence.evidenceId())))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            c.tx(() -> c.dsl.execute("TRUNCATE account_recent_reauthentication_consumptions")))
        .isInstanceOf(DataAccessException.class);
    assertThat(c.count("SELECT count(*) FROM account_recent_reauthentication_consumptions"))
        .isEqualTo(1L);
  }

  private static AccountTenantCreationIntentRepository.Request intentRequest(
      Account account,
      UUID requestId,
      UUID creationOperationId,
      UUID gameDesignCreationRequestId,
      UUID evidenceId,
      UUID creatorPartyId,
      UUID consentOperationId,
      int consentStatementVersion) {
    return new AccountTenantCreationIntentRepository.Request(
        requestId,
        creationOperationId,
        gameDesignCreationRequestId,
        account.getAccountUuid(),
        "test-game",
        "source-game-tenant",
        "Test game",
        null,
        evidenceId,
        creatorPartyId,
        consentOperationId,
        consentStatementVersion,
        true);
  }

  private static AccountTenantCreationIntentRepository.Request changeIntent(
      AccountTenantCreationIntentRepository.Request original,
      UUID initiatingAccountId,
      UUID gameDesignCreationRequestId,
      String targetNamespace,
      String sourceGameTenantKey,
      String name,
      String description,
      UUID creatorPartyId,
      UUID consentOperationId,
      int consentStatementVersion) {
    return new AccountTenantCreationIntentRepository.Request(
        original.requestId(),
        original.creationOperationId(),
        gameDesignCreationRequestId,
        initiatingAccountId,
        targetNamespace,
        sourceGameTenantKey,
        name,
        description,
        original.recentReauthenticationEvidenceId(),
        creatorPartyId,
        consentOperationId,
        consentStatementVersion,
        original.affirmativeConsent());
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Expected recent-reauthentication transaction boundary");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted recent-reauthentication transaction boundary");
    }
  }

  private static boolean billingReplayWaitsByLock(
      Context c, int holderPid, int leadPid, int followerPid) {
    return Boolean.TRUE.equals(
        c.dsl
            .fetchSingle(
                """
                SELECT ? = ANY(pg_blocking_pids(?))
                   AND ? = ANY(pg_blocking_pids(?))
                   AND EXISTS (
                     SELECT 1 FROM pg_locks
                     WHERE pid = ? AND NOT granted AND locktype = 'advisory')
                   AND EXISTS (
                     SELECT 1 FROM pg_locks
                     WHERE pid = ? AND NOT granted
                       AND (locktype = 'transactionid'
                         OR (locktype = 'tuple' AND relation = 'accounts'::regclass)))
                """,
                holderPid,
                leadPid,
                leadPid,
                followerPid,
                leadPid,
                followerPid)
            .get(0, Boolean.class));
  }

  private static void awaitBlocked(Context c, int waitingPid, int blockerPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      var observed =
          Objects.requireNonNull(
              c.dsl.fetchOne(
                  "SELECT ? = ANY(pg_blocking_pids(?)) AS blocked", blockerPid, waitingPid));
      if (Boolean.TRUE.equals(observed.get("blocked", Boolean.class))) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new IllegalStateException("Concurrent consume did not wait on the exact evidence row");
  }

  private static Context context() {
    return context(true);
  }

  private static Context context(boolean installApprovedPolicySources) {
    return contextAtVersion(installApprovedPolicySources, MigrationVersion.LATEST);
  }

  private static Context contextBeforePolicySourceOrdering() {
    return contextAtVersion(true, MigrationVersion.fromVersion("1018"));
  }

  private static Context contextWithHistoricalEvidenceSchema() {
    return contextAtVersion(true, MigrationVersion.fromVersion("1018"));
  }

  private static Context contextAtVersion(
      boolean installApprovedPolicySources, MigrationVersion migrationTarget) {
    return contextAtVersion(installApprovedPolicySources, migrationTarget, false);
  }

  private static Context contextAtVersion(
      boolean installApprovedPolicySources,
      MigrationVersion migrationTarget,
      boolean spyPolicyResolver) {
    String schema = "recent_reauth_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .locations("classpath:db/migration")
        .target(migrationTarget)
        .load()
        .migrate();
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var manager = new DataSourceTransactionManager(source);
    var transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    if (installApprovedPolicySources) {
      transaction.executeWithoutResult(ignored -> {
        dsl.execute(
            "INSERT INTO account_recent_reauthentication_policy_values "
                + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
                + "VALUES ('PLATFORM', 1, 300, 30), ('DEPLOYMENT', 1, 300, 30)");
        dsl.execute(
            "INSERT INTO account_recent_reauthentication_policy_current "
                + "(policy_scope, policy_version) VALUES ('PLATFORM', 1), ('DEPLOYMENT', 1)");
      });
    }
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var sourceEvidence = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
    var accounts = new AccountRepository(dsl, sourceEvidence);
    var challenges = new AccountEmailLoginChallengeRepository(dsl);
    var primary =
        new AccountServiceImpl(
            accounts,
            generations,
            sourceEvidence,
            outbox,
            mock(AccountPasswordResetOperationRepository.class),
            mock(AccountLogoutAllOperationRepository.class),
            mock(AccountSecurityStateOperationRepository.class),
            mock(AccountPasswordResetDraftSourceChangeRepository.class),
            mock(AccountAuditOutboxRepository.class),
            mock(AccountJoinOperationRepository.class),
            challenges,
            null,
            null,
            Mappers.getMapper(AccountMapper.class),
            null,
            null,
            null,
            org.mockito.Mockito.mock(RetainedSubscriptionEvidenceRepository.class),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            manager);
    var evidence = new AccountRecentReauthenticationRepository(dsl);
    var policyRepository = new AccountRecentReauthenticationPolicyRepository(dsl);
    var policies = spyPolicyResolver ? org.mockito.Mockito.spy(policyRepository) : policyRepository;
    var clock = new MutableClock(BASE);
    Path custody = keyRoot.resolve(UUID.randomUUID().toString());
    writeCustody(custody.resolve("encryption"), "active enc1 " + encodedKey(11));
    writeCustody(custody.resolve("request-mac"), "active mac1 " + encodedKey(29));
    var crypto =
        new AccountControlUiResponseCryptography(new AccountControlUiKeyring(custody), clock);
    var service =
        new AccountRecentReauthenticationService(
            primary, accounts, generations, evidence, policies, manager, clock, crypto);
    return new Context(
        dsl,
        accounts,
        challenges,
        generations,
        evidence,
        policies,
        service,
        transaction,
        clock,
        source,
        schema,
        custody);
  }

  private static String encodedKey(int value) {
    byte[] bytes = new byte[32];
    Arrays.fill(bytes, (byte) value);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** Exact historical fixture readback before the replay-proof relation exists. */
  private static AccountRecentReauthenticationEvidence readHistoricalEvidence(
      Context c, UUID evidenceId) {
    Record row = c.evidenceRow(evidenceId);
    return new AccountRecentReauthenticationEvidence(
        row.get("evidence_id", UUID.class),
        row.get("request_id", UUID.class),
        row.get("account_uuid", UUID.class),
        row.get("purpose", String.class),
        row.get("creation_operation_id", UUID.class),
        row.get("request_digest", String.class),
        net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance.fromStorageValue(
            row.get("identity_provenance", String.class)),
        row.get("account_uuid_source_numeric_id", Long.class),
        AccountLifecycleState.valueOf(row.get("account_lifecycle_state", String.class)),
        row.get("account_authority_generation", Long.class),
        row.get("account_authority_source_version", Long.class),
        row.get("issuance_fence", Long.class),
        row.get("issuance_fence_source_version", Long.class),
        row.get("platform_policy_version", Long.class),
        row.get("deployment_policy_version", Long.class),
        row.get("effective_policy_version", String.class),
        row.get("recent_age_seconds", Long.class),
        row.get("max_clock_skew_seconds", Long.class),
        row.get("issued_at", java.time.OffsetDateTime.class).toInstant());
  }

  private static AccountControlUiActorService controlledBillingActors(Context c, Account account) {
    return controlledBillingActors(c, account, () -> {});
  }

  private static AccountControlUiActorService controlledBillingActors(
      Context c, Account account, Runnable beforeActor) {
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account.getAccountUuid());
    var actors = mock(AccountControlUiActorService.class);
    when(actors.withCurrentAccount(eq("controlled-bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<AccountControlUiActorService.AccountAuthenticatedActor, ?>
              action = call.getArgument(1);
          return c.tx(() -> {
            beforeActor.run();
            return action.apply(actor);
          });
        });
    return actors;
  }

  private static AccountRecentReauthenticationEvidence.BillingContext billingContext(
      Account account, UUID subscriptionId, UUID originalRequestId, UUID authorizationRequestId) {
    return billingContext(
        account, subscriptionId, originalRequestId, authorizationRequestId, BASE.plusSeconds(60));
  }

  private static AccountRecentReauthenticationEvidence.BillingContext billingContext(
      Account account,
      UUID subscriptionId,
      UUID originalRequestId,
      UUID authorizationRequestId,
      Instant invoiceExpiry) {
    return new AccountRecentReauthenticationEvidence.BillingContext(
        account.getAccountUuid(),
        subscriptionId,
        originalRequestId,
        "sha256:" + "d".repeat(64),
        1L,
        invoiceExpiry,
        authorizationRequestId,
        0L,
        AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.INITIAL_CONFIRMATION);
  }

  private static Instant billingDatabaseTime(Context c) {
    return c.dsl
        .fetchSingle("SELECT clock_timestamp()")
        .get(0, java.time.OffsetDateTime.class)
        .toInstant();
  }

  private static AccountRecentReauthenticationService.Request billingRequest(
      Account account,
      UUID requestId,
      UUID operationId,
      AccountRecentReauthenticationEvidence.BillingContext binding) {
    return new AccountRecentReauthenticationService.Request(
        requestId,
        account.getAccountUuid(),
        AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
        operationId,
        binding,
        account.getEmail(),
        OTP);
  }

  private static void installBillingPolicy(Context c) {
    c.tx(() -> {
      c.dsl.execute(
          "INSERT INTO account_billing_reauthentication_policy_values "
              + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
              + "VALUES ('PLATFORM', 1, 300, 30), ('DEPLOYMENT', 1, 300, 30)");
      return c.dsl.execute(
          "INSERT INTO account_billing_reauthentication_policy_current "
              + "(policy_scope, policy_version) VALUES ('PLATFORM', 1), ('DEPLOYMENT', 1)");
    });
  }

  private static void assertHistoricalEvidence(Context c, UUID id, Record original) {
    Record retained = c.evidenceRow(id);
    assertThat(retained.into(original.fields())).isEqualTo(original);
    assertThat(
            Arrays.stream(retained.fields())
                .map(field -> field.getName())
                .filter(name -> name.startsWith("billing_context_"))
                .toList())
        .hasSize(9)
        .allMatch(name -> retained.get(name) == null);
  }

  /** Controlled pre-migration evidence fixture using actual Account and policy source guards. */
  private static UUID insertEvidenceWithoutMac(
      Context c, Account account, UUID requestId, UUID operationId) {
    return insertEvidenceWithoutMac(
        c, account, requestId, operationId, AccountRecentReauthenticationPolicy.PURPOSE);
  }

  private static UUID insertEvidenceWithoutMac(
      Context c, Account account, UUID requestId, UUID operationId, String purpose) {
    UUID evidenceId = UUID.randomUUID();
    String payload =
        "account-recent-reauthentication-request/v1\nrequestId="
            + requestId
            + "\naccountId="
            + account.getAccountUuid()
            + "\npurpose="
            + purpose
            + "\ncreationOperationId="
            + operationId
            + "\n";
    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
    String digest;
    try {
      digest =
          "sha256:"
              + java.util.HexFormat.of()
                  .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    var policy =
        AccountRecentReauthenticationPolicy.resolve(
            purpose,
            new AccountRecentReauthenticationPolicy.PlatformValue(1, 300, 30),
            new AccountRecentReauthenticationPolicy.DeploymentValue(1, 300, 30));
    c.tx(() -> {
      var authority = c.generations.read(AuthorityScope.account(account.getAccountUuid()));
      var fence = authority.issuanceFence();
      return c.dsl.execute(
          "INSERT INTO account_recent_reauthentication_evidence"
              + " (evidence_id, request_id, account_uuid, purpose, creation_operation_id, request_payload, request_digest,"
              + " identity_provenance, account_uuid_source_numeric_id, account_lifecycle_state, account_authority_generation,"
              + " account_authority_source_version, issuance_fence, issuance_fence_source_version, platform_policy_version,"
              + " deployment_policy_version, effective_policy_version, recent_age_seconds, max_clock_skew_seconds, issued_at)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1, ?, 300, 30, ?::timestamptz)",
          evidenceId,
          requestId,
          account.getAccountUuid(),
          purpose,
          operationId,
          bytes,
          digest,
          account.getAccountUuidProvenance().name(),
          account.getAccountUuidSourceNumericId(),
          account.getLifecycleState().name(),
          authority.generation(),
          authority.sourceVersion(),
          fence.value(),
          fence.sourceVersion(),
          policy.effectivePolicyVersion(),
          java.time.OffsetDateTime.ofInstant(c.clock.instant(), ZoneOffset.UTC));
    });
    return evidenceId;
  }

  private static void writeCustody(Path directory, String entries) {
    try {
      Files.createDirectories(directory);
      Files.writeString(
          directory.resolve("keyring"),
          "firemud-account-response-envelope-keyring-v1\n" + entries + "\n");
    } catch (IOException failure) {
      throw new IllegalStateException("Test-only custody creation failed", failure);
    }
  }

  private static String hash(String secret) {
    char[] chars = secret.toCharArray();
    var argon = Argon2Factory.create();
    try {
      return argon.hash(2, 4096, 1, chars);
    } finally {
      argon.wipeArray(chars);
    }
  }

  private record Context(
      DSLContext dsl,
      AccountRepository accounts,
      AccountEmailLoginChallengeRepository challenges,
      AccountAuthorityGenerationRepository generations,
      AccountRecentReauthenticationRepository evidenceRepository,
      AccountRecentReauthenticationPolicyRepository policies,
      AccountRecentReauthenticationService service,
      TransactionTemplate transaction,
      MutableClock clock,
      DriverManagerDataSource source,
      String schema,
      Path custody) {
    <T> T tx(Supplier<T> action) {
      return transaction.execute(ignored -> action.get());
    }

    Account account(String modes) {
      Account account = new Account();
      String suffix = UUID.randomUUID().toString();
      account.setUsername("recent-reauth-" + suffix);
      account.setEmail(suffix + "@example.test");
      account.setPasswordHash(hash(PASSWORD));
      account.setRole("player");
      account.setLoginAuthModes(modes);
      account.setLifecycleState(AccountLifecycleState.ACTIVE);
      return tx(() -> accounts.save(account));
    }

    AccountRecentReauthenticationService.Request request(
        Account account, UUID requestId, UUID operationId, String secret) {
      return new AccountRecentReauthenticationService.Request(
          requestId,
          account.getAccountUuid(),
          AccountRecentReauthenticationPolicy.PURPOSE,
          operationId,
          account.getEmail(),
          secret);
    }

    AccountEmailLoginChallenge challenge(Account account) {
      return tx(() -> {
        var challenge = new AccountEmailLoginChallenge();
        var now = LocalDateTime.now().withNano(0);
        challenge.setAccountId(account.getId());
        challenge.setCodeHash(hash(OTP));
        challenge.setExpiresAt(now.plusMinutes(5));
        challenge.setResendAvailableAt(now.plusMinutes(1));
        challenge.setCreatedAt(now);
        challenge.setUpdatedAt(now);
        return challenges.save(challenge);
      });
    }

    AccountRecentReauthenticationService.Validation consume(
        AccountRecentReauthenticationEvidence evidence,
        UUID accountId,
        String purpose,
        UUID operationId) {
      return tx(() -> service.validateAndConsumeLocked(evidence, accountId, purpose, operationId));
    }

    AccountRecentReauthenticationEvidence validatePending(
        AccountRecentReauthenticationEvidence evidence) {
      return tx(() ->
          service.validatePendingCreationLocked(
              evidence, evidence.accountId(), evidence.purpose(), evidence.creationOperationId()));
    }

    Record evidenceRow(UUID evidenceId) {
      return Objects.requireNonNull(
          dsl.fetchOne(
              "SELECT * FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
              evidenceId));
    }

    String evidenceXmin(UUID evidenceId) {
      return Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT xmin::text FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
                  evidenceId))
          .get(0, String.class);
    }

    long count(String query, Object... parameters) {
      return Objects.requireNonNull(dsl.fetchOne(query, parameters)).get(0, Long.class);
    }

    int pid() {
      return Objects.requireNonNull(dsl.fetchOne("SELECT pg_backend_pid() AS pid"))
          .get("pid", Integer.class);
    }

    void migrateToLatest() {
      Flyway.configure()
          .dataSource(source)
          .schemas(schema)
          .defaultSchema(schema)
          .placeholders(Map.of("serviceSchema", schema))
          .locations("classpath:db/migration")
          .load()
          .migrate();
    }
  }

  private static final class MutableClock extends Clock {
    private Instant instant;

    private MutableClock(Instant instant) {
      this.instant = instant;
    }

    void set(Instant next) {
      instant = next;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      if (!ZoneOffset.UTC.equals(zone)) {
        throw new IllegalArgumentException("Test clock is fixed to UTC");
      }
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }

  private record BillingAttempt(
      AccountRecentReauthenticationEvidence evidence, RuntimeException failure) {}
}
