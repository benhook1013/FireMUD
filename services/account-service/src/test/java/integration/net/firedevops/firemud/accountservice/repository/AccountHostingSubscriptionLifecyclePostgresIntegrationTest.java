package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.stripe.exception.StripeException;
import com.stripe.model.StripeObject;
import com.stripe.net.ApiMode;
import com.stripe.net.ApiResource.RequestMethod;
import com.stripe.net.BaseAddress;
import com.stripe.net.RequestOptions;
import com.stripe.net.StripeResponseGetter;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import integration.net.firedevops.firemud.accountservice.repository.CanonicalHostingSubscriptionTestFixture;
import integration.net.firedevops.firemud.accountservice.repository.CanonicalHostingSubscriptionTestFixture.MutableClock;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecyclePolicy.RecoveryTiming;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecyclePolicy.Status;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ReconciliationLimits;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.TransitionResult;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionTerminalResolution.AuthorizedActor;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionTerminalResolution.Request;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreateRequest.OwnerFence;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreateRequest.ProducerEvidence;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService;
import net.firedevops.firemud.accountservice.service.session.AccountHostingFirstInvoicePaymentService;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationService;
import net.firedevops.firemud.common.account.authority.TenantAuthorityEventV1Codec;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorDigest;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Actual PostgreSQL + actual Stripe SDK over CONTROLLED transport. Initial positive authority uses
 * real primary reauthentication, exact billing consent and a verified test-signed first invoice.
 * Creator/customer/wallet, policy and signing-key inputs are controlled, not live Stripe or
 * protected production-custody qualification. No trigger is disabled, no confirmed SDK value is
 * fabricated, and no remote Stripe call is made.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountHostingSubscriptionLifecyclePostgresIntegrationTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final AtomicLong ROWS = new AtomicLong(10_000);

  @TempDir static Path custodyRoot;

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void originalProvisioningClaimWaitsDuringSignedLifecyclePreparation() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var confirmation = paidClaim(f);
    UUID creationId = f.creation().requestId();
    UUID attemptId =
        one(
                c,
                "SELECT last_attempt_id FROM subscription_provisioning_work WHERE request_id = ?",
                creationId)
            .get("last_attempt_id", UUID.class);
    var before = f.service().claimProvisioning(creationId, 1L, attemptId);
    assertThat(before.disposition())
        .isEqualTo(AccountHostingSubscriptionLifecycleRepository.Disposition.WAITING);
    assertThat(before.claim()).isNull();

    var prepared =
        in(
            c,
            () ->
                f.owner()
                    .prepare(
                        confirmation.lifecycleRequestId(),
                        creationId,
                        confirmation.expectedRowVersion(),
                        f.providerId(),
                        null));
    assertThat(prepared.outcome()).isEqualTo(Outcome.READY);
    assertThat(
            one(
                    c,
                    "SELECT lifecycle_inflight_request_id FROM subscription WHERE subscription_id = ?",
                    f.creation().subscriptionId())
                .get("lifecycle_inflight_request_id", UUID.class))
        .isEqualTo(confirmation.lifecycleRequestId());

    var replay = f.service().claimProvisioning(creationId, 1L, attemptId);
    assertThat(replay).isEqualTo(before);
    assertThat(count(c, "subscription_provisioning_attempts")).isOne();
    assertThat(count(c, "subscription_provider_dispatch_claim")).isOne();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
  }

  @Test
  void actualSdkReadCommitsExactMappingReceiptCanonicalStreamsAndConsistentReaderThenReplays() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    UUID request = claim.lifecycleRequestId();
    var committed =
        f.service()
            .reconcile(
                request,
                f.creation().requestId(),
                claim.expectedRowVersion(),
                f.providerId(),
                null);
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(committed.committedRowVersion()).isEqualTo(5);
    assertThat(
            in(
                c,
                () ->
                    new AccountHostingFirstInvoicePaymentRepository(c.dsl(), c.intents(), f.clock())
                        .completed(f.creation().subscriptionId(), request)))
        .isTrue();
    assertThat(
            one(
                    c,
                    "SELECT completion.committed_transaction_id = receipt.committed_transaction_id "
                        + "AND audit.xmin::text::BIGINT = mod(completion.committed_transaction_id, 4294967296) AS same_transaction "
                        + "FROM subscription_first_invoice_completions completion JOIN subscription_lifecycle_receipts receipt "
                        + "ON receipt.request_id = completion.lifecycle_request_id JOIN account_audit_outbox audit "
                        + "ON audit.audit_event_id = completion.audit_event_id WHERE completion.lifecycle_request_id = ?",
                    request)
                .get("same_transaction", Boolean.class))
        .isTrue();
    assertThat(
            one(
                    c,
                    """
                    SELECT audit.payload::JSONB @> jsonb_build_object(
                        'checkoutRequestId', consent.request_id::TEXT,
                        'subscriptionId', consent.subscription_id::TEXT,
                        'invoiceId', invoice.invoice_id,
                        'paymentIntentId', invoice.payment_intent_id) AS exact_identity
                    FROM subscription_first_invoice_completions completion
                    JOIN subscription_first_invoice_confirmations consent
                      ON consent.request_id = completion.request_id
                    JOIN subscription_first_invoices invoice
                      ON (invoice.subscription_id, invoice.tuple_digest)
                         = (consent.subscription_id, consent.tuple_digest)
                    JOIN account_audit_outbox audit ON audit.audit_event_id = completion.audit_event_id
                    WHERE completion.lifecycle_request_id = ?
                    """,
                    request)
                .get("exact_identity", Boolean.class))
        .isTrue();
    for (String table :
        List.of(
            "subscription_first_invoices",
            "subscription_first_invoice_confirmations",
            "subscription_first_invoice_dispatches",
            "subscription_first_invoice_success_evidence",
            "subscription_first_invoice_completions")) {
      assertSqlState(
          "23514",
          () -> c.setup().execute("UPDATE " + table + " SET subscription_id = subscription_id"));
    }
    var current = f.service().readCurrent(f.creation().tenantId());
    assertThat(current.subscriptionStatus()).isEqualTo(Status.ACTIVE);
    assertThat(current.gameplayAvailable()).isTrue();
    assertThat(current.allowPublicJoin()).isTrue();
    assertThat(current.current().planQuote()).isEqualTo(f.creation().planQuote());
    assertThat(current.current().providerSubscriptionId()).isEqualTo(f.providerId());
    assertThat(current.entitlementVersion()).isOne();
    assertThat(current.tenantBillingSequence()).isOne();
    assertThat(current.tenantAuthorityEvent().tenantBillingSequence())
        .isEqualTo(current.tenantBillingSequence());
    assertThat(current.tenantAuthorityEvent().tenantBillingEventDigest())
        .isEqualTo(current.billingEventDigest());
    var source =
        one(
            c,
            "SELECT * FROM account_tenant_authority_source_records WHERE tenant_uuid = ?",
            f.creation().tenantId());
    assertThat(source.get("last_request_id", UUID.class)).isEqualTo(request);
    assertThat(source.get("current_generation", Long.class)).isEqualTo(2);
    assertThat(
            one(
                    c,
                    "SELECT o.recorded_transaction_id = r.committed_transaction_id AS same_transaction "
                        + "FROM subscription_lifecycle_observations o JOIN subscription_lifecycle_receipts r USING (attempt_id) WHERE r.request_id = ?",
                    request)
                .get("same_transaction", Boolean.class))
        .isTrue();
    assertThat(
            one(
                    c,
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    f.creation().requestId())
                .get("phase", String.class))
        .isEqualTo("CONFIRMED");
    assertThat(count(c, "subscription_provider_history")).isOne();
    assertThat(count(c, "account_demo_tenant_entitlements")).isZero();
    int reads = f.transport().reads;
    assertThat(
            f.service()
                .reconcile(
                    request,
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null))
        .isEqualTo(committed);
    assertThat(f.transport().reads).isEqualTo(reads);
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "account_tenant_entitlement_outbox_events")).isOne();
    assertThat(count(c, "account_authority_outbox_events")).isOne();
    assertThatThrownBy(() ->
            f.service()
                .reconcile(
                    request,
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    "sub_other",
                    null))
        .hasMessageContaining("IDEMPOTENCY_CONFLICT");
    assertThat(f.transport().reads).isEqualTo(reads);
  }

  @Test
  void productionCompletionRefusesAuditWithoutSubscriptionIdentityAndRollsBack() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    var prepared =
        in(
            c,
            () ->
                f.owner()
                    .prepare(
                        claim.lifecycleRequestId(),
                        f.creation().requestId(),
                        claim.expectedRowVersion(),
                        f.providerId(),
                        null));
    var observed = f.observer().observe(prepared.binding());
    var before = firstInvoiceImage(c);
    c.setup()
        .execute(
            """
            CREATE FUNCTION missing_first_invoice_audit_subscription_fixture()
            RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE incomplete_id UUID := gen_random_uuid();
            BEGIN
                INSERT INTO account_audit_outbox (
                    audit_event_id, scope, tenant_id, tenant_identity_version, tenant_uuid,
                    producer_service, event_type, occurred_at, schema_version,
                    payload_digest_version, payload_digest, payload, delivery_status)
                SELECT incomplete_id, audit.scope, audit.tenant_id, audit.tenant_identity_version,
                    audit.tenant_uuid, audit.producer_service, audit.event_type, audit.occurred_at,
                    audit.schema_version, audit.payload_digest_version,
                    'sha256:' || encode(sha256(convert_to(incomplete.payload, 'UTF8')), 'hex'),
                    incomplete.payload, audit.delivery_status
                FROM account_audit_outbox audit
                CROSS JOIN LATERAL (
                    SELECT (audit.payload::jsonb - 'subscriptionId')::text AS payload
                ) incomplete
                WHERE audit.audit_event_id = NEW.audit_event_id;
                IF NOT FOUND THEN
                    RAISE EXCEPTION 'Fixture expected the actual first-invoice completion audit';
                END IF;
                NEW.audit_event_id := incomplete_id;
                RETURN NEW;
            END;
            $$
            """);
    // The base completion validator sees the authentic audit. The next production guard must
    // refuse the well-formed audit envelope without its checkout subscription identity.
    c.setup()
        .execute(
            """
            CREATE TRIGGER first_invoice_completion_audit_fixture
                BEFORE INSERT ON subscription_first_invoice_completions
                FOR EACH ROW EXECUTE FUNCTION missing_first_invoice_audit_subscription_fixture()
            """);
    assertSqlState(
        "23514",
        "First-invoice completion audit requires exact checkout and provider identifiers",
        "first_invoice_completion_audit_identity",
        () -> in(c, () -> f.owner().apply(prepared, observed)));
    assertThat(firstInvoiceImage(c)).isEqualTo(before);

    c.setup()
        .execute(
            "DROP TRIGGER first_invoice_completion_audit_fixture ON subscription_first_invoice_completions");
    var observedAgain = f.observer().observe(prepared.binding());
    var completed = in(c, () -> f.owner().apply(prepared, observedAgain));
    assertThat(completed.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(count(c, "subscription_first_invoice_completions")).isOne();
  }

  @Test
  void confirmedWorkRejectsMissingOrMismatchedFirstInvoiceCompletionAndRollsBackFulfillment() {
    for (String fault : List.of("missing", "tuple", "receipt", "transaction")) {
      Context c = context("1041");
      Fixture f = fixture(c);
      var claim = paidClaim(f);
      var prepared =
          in(
              c,
              () ->
                  f.owner()
                      .prepare(
                          claim.lifecycleRequestId(),
                          f.creation().requestId(),
                          claim.expectedRowVersion(),
                          f.providerId(),
                          null));
      var sdk = f.observer().observe(prepared.binding());
      List<String> before = firstInvoiceImage(c);
      // PostgreSQL orders same-kind triggers by name. This fault runs after the genuine
      // first_invoice_completion validator, changing only otherwise schema-valid evidence.
      // All production validators, foreign keys and deferred guards remain enabled.
      String mutation =
          switch (fault) {
            case "missing" -> "RETURN NULL;";
            case "tuple" ->
                "NEW.tuple_digest := 'sha256:' || repeat(CASE WHEN NEW.tuple_digest = 'sha256:' || repeat('b', 64) THEN 'c' ELSE 'b' END, 64);";
            case "receipt" ->
                "NEW.receipt_digest := 'sha256:' || repeat(CASE WHEN NEW.receipt_digest = 'sha256:' || repeat('b', 64) THEN 'c' ELSE 'b' END, 64);";
            case "transaction" ->
                "NEW.committed_transaction_id := NEW.committed_transaction_id + 1;";
            default -> throw new AssertionError("Unknown completion fault: " + fault);
          };
      c.setup()
          .execute(
              "CREATE FUNCTION reject_exact_first_invoice_completion() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                  + mutation
                  + " RETURN NEW; END; $$");
      c.setup()
          .execute(
              "CREATE TRIGGER zz_first_invoice_completion_fault BEFORE INSERT ON subscription_first_invoice_completions FOR EACH ROW EXECUTE FUNCTION reject_exact_first_invoice_completion()");
      AtomicInteger applied = new AtomicInteger();
      boolean wrongCheckoutTuple = "tuple".equals(fault);
      assertSqlState(
          "23514",
          wrongCheckoutTuple
              ? "Provisioning confirmation lacks its exact lifecycle receipt"
              : "First authorizing hosting receipt requires same-transaction checkout completion",
          wrongCheckoutTuple ? null : "first_invoice_receipt_completion_consistency",
          () ->
              in(
                  c,
                  () -> {
                    var result = f.owner().apply(prepared, sdk);
                    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
                    assertThat(c.dsl().fetchCount(DSL.table("subscription_lifecycle_receipts")))
                        .isOne();
                    assertThat(
                            c.dsl()
                                .fetchCount(DSL.table("account_tenant_entitlement_outbox_events")))
                        .isOne();
                    assertThat(c.dsl().fetchCount(DSL.table("account_authority_outbox_events")))
                        .isOne();
                    applied.incrementAndGet();
                    c.dsl()
                        .execute(
                            "SET CONSTRAINTS first_invoice_receipt_completion_consistency IMMEDIATE");
                    return result;
                  }));
      assertThat(applied).as(fault).hasValue(1);
      assertThat(firstInvoiceImage(c)).as(fault).isEqualTo(before);
      assertThat(
              one(
                      c,
                      "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                      f.creation().requestId())
                  .get("phase", String.class))
          .isEqualTo("AWAITING_PAYMENT");
    }
  }

  @Test
  void originalProvisioningClaimStillCannotConfirmWithoutItsExactLifecycleReceipt() {
    Context c = context("1041");
    Fixture f = fixture(c);
    claim(f);
    List<String> before = firstInvoiceImage(c);
    assertSqlState(
        "23514",
        "Provisioning confirmation lacks its exact lifecycle receipt",
        () ->
            in(
                c,
                () ->
                    c.dsl()
                        .execute(
                            "UPDATE subscription_provisioning_work SET phase = 'CONFIRMED', row_version = row_version + 1 WHERE request_id = ?",
                            f.creation().requestId())));
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
  }

  @Test
  void providerActiveOrTrialingWithoutFirstInvoiceConsentCannotCreateHostingAuthority() {
    for (String status : List.of("active", "trialing")) {
      Context c = context("1041");
      Fixture f = fixture(c);
      f.transport().json = response(f, status);
      var claim = claim(f);
      var result =
          f.service()
              .reconcile(
                  UUID.randomUUID(),
                  f.creation().requestId(),
                  claim.subscriptionRowVersion(),
                  f.providerId(),
                  claim.attemptId());
      assertThat(result.outcome()).as(status).isEqualTo(Outcome.RECONCILING);
      assertThat(result.reason()).isEqualTo("TERMINAL_CANCELLATION_UNCONFIRMED");
      assertThat(result.committedRowVersion()).isZero();
      for (String table :
          List.of(
              "subscription_provider_history",
              "subscription_first_invoices",
              "subscription_first_invoice_confirmations",
              "subscription_first_invoice_dispatches",
              "subscription_first_invoice_success_evidence",
              "subscription_first_invoice_completions",
              "subscription_lifecycle_receipts",
              "account_tenant_entitlement_outbox_events")) {
        assertThat(count(c, table)).as(table).isZero();
      }
      assertThat(
              one(
                      c,
                      "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                      f.creation().requestId())
                  .get("released_at"))
          .isNull();
      assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
          .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    }
  }

  @Test
  void signedIntakeCommitsBeforeCandidateLookupRefuses() throws Exception {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var delivery = checkout.unconfirmedSignedSuccess();
    var verified = checkout.verifier().verify(delivery.payload(), delivery.signature());
    var payments = mock(AccountHostingFirstInvoicePaymentRepository.class);
    var provider = mock(StripeHostingFirstInvoicePaymentClient.class);
    var lifecycle = mock(AccountHostingSubscriptionLifecycleService.class);
    when(payments.candidateForSignedEvent(any()))
        .thenAnswer(invocation -> {
          VerifiedEvent candidate = invocation.getArgument(0);
          assertThat(candidate.providerEventId()).isEqualTo(verified.providerEventId());
          var committedIntake =
              c.setup()
                  .fetchSingle(
                      "SELECT raw_payload, payload_sha256, processing_status "
                          + "FROM stripe_event_inbox WHERE provider_event_id = ?",
                      verified.providerEventId());
          assertThat(committedIntake.get("raw_payload", byte[].class))
              .containsExactly(delivery.payload().getBytes(StandardCharsets.UTF_8));
          assertThat(committedIntake.get("payload_sha256", String.class))
              .isEqualTo(verified.payloadSha256());
          assertThat(committedIntake.get("processing_status", String.class)).isEqualTo("PENDING");
          throw new IllegalStateException("Controlled candidate lookup refusal");
        });
    var owner =
        new AccountHostingFirstInvoicePaymentService(
            mock(AccountControlUiActorService.class),
            mock(AccountRecentReauthenticationService.class),
            payments,
            new StripeEventInboxRepository(c.dsl()),
            provider,
            checkout.verifier(),
            lifecycle,
            new DataSourceTransactionManager(c.source()));

    assertThatThrownBy(() -> owner.completeSigned(delivery.payload(), delivery.signature()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Controlled candidate lookup refusal");

    var retained =
        one(
            c,
            "SELECT raw_payload, payload_sha256, processing_status FROM stripe_event_inbox WHERE provider_event_id = ?",
            verified.providerEventId());
    assertThat(retained.get("raw_payload", byte[].class))
        .containsExactly(delivery.payload().getBytes(StandardCharsets.UTF_8));
    assertThat(retained.get("payload_sha256", String.class)).isEqualTo(verified.payloadSha256());
    assertThat(retained.get("processing_status", String.class)).isEqualTo("PENDING");
    verifyNoInteractions(provider, lifecycle);
  }

  @Test
  void lateSignedSuccessCompletesConsumedAuthorizationWithoutAnotherProviderConfirmation()
      throws Exception {
    Context c = context("1041");
    Fixture f = fixture(c);
    in(
        c,
        () ->
            c.dsl()
                .execute(
                    "INSERT INTO account_billing_reauthentication_policy_values "
                        + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
                        + "VALUES ('PLATFORM',1,20,5),('DEPLOYMENT',1,20,5)"));
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            owner(c, f.clock(), c.intents(), Duration.ofMinutes(1)),
            custodyRoot);
    var provisionalSuccess = checkout.unconfirmedSignedSuccess();
    var authorized = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var successEventAtProviderSuccess = checkout.signedSuccess();
    assertThat(successEventAtProviderSuccess.payload()).isNotEqualTo(provisionalSuccess.payload());
    long eventCreatedAt = f.clock().instant().getEpochSecond();
    assertThat(successEventAtProviderSuccess.payload()).contains("\"created\":" + eventCreatedAt);
    var generations = new AccountAuthorityGenerationRepository(c.dsl());
    var accountScope =
        AccountAuthorityGenerationRepository.AuthorityScope.account(
            f.creation().owner().accountUuid());
    var authorityBefore = in(c, () -> generations.read(accountScope));
    var accounts =
        new AccountRepository(
            c.dsl(),
            new AccountAuthoritySourceEvidenceRepository(
                c.dsl(), generations, new AccountAuthorityOutboxRepository(c.dsl())));
    in(
        c,
        () -> {
          var account =
              accounts.findByAccountUuidForUpdate(f.creation().owner().accountUuid()).orElseThrow();
          account.setRole("admin");
          return accounts.save(account);
        });
    assertThat(in(c, () -> generations.read(accountScope)).generation())
        .isGreaterThan(authorityBefore.generation());
    // This generic source advance cannot renew actor/charge authority, but cannot erase an already
    // consumed exact payment authorization or prevent read-only signed outcome reconciliation.
    f.clock().advance(Duration.ofSeconds(301));
    assertThat(f.clock().instant()).isAfter(authorized.validUntil());
    var redeliveredSuccessEvent = checkout.signedSuccess();
    assertThat(redeliveredSuccessEvent.payload())
        .isEqualTo(successEventAtProviderSuccess.payload());
    assertThat(redeliveredSuccessEvent.signature())
        .contains("t=" + f.clock().instant().getEpochSecond());
    var owner =
        new net.firedevops.firemud.accountservice.service.session
            .AccountHostingFirstInvoicePaymentService(
            mock(
                net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                    .class),
            mock(
                net.firedevops.firemud.accountservice.service.session
                    .AccountRecentReauthenticationService.class),
            checkout.payments(),
            new StripeEventInboxRepository(c.dsl()),
            checkout.provider(),
            checkout.verifier(),
            f.service(),
            new DataSourceTransactionManager(c.source()));
    c.tx()
        .executeWithoutResult(status -> {
          c.dsl().execute("SET LOCAL statement_timeout = '20s'");
          c.dsl()
              .execute(
                  "SELECT pg_sleep_until(?::timestamptz)",
                  authorized.validUntil().plusMillis(20).atOffset(ZoneOffset.UTC));
          assertThat(
                  c.dsl()
                      .fetchSingle("SELECT clock_timestamp()")
                      .get(0, OffsetDateTime.class)
                      .toInstant())
              .isAfter(authorized.validUntil());
        });
    var completion =
        owner.completeSigned(
            redeliveredSuccessEvent.payload(), redeliveredSuccessEvent.signature());
    assertThat(completion.state()).isEqualTo("COMMITTED");
    assertThat(completion.requestId()).isEqualTo(authorized.requestId());
    var retained =
        in(
            c,
            () -> checkout.payments().retainedSuccess(f.creation().subscriptionId()).orElseThrow());
    assertThat(retained.requestId()).isEqualTo(completion.requestId());
    assertThat(f.service().readCurrent(f.creation().tenantId()).receiptRequestId())
        .isEqualTo(retained.lifecycleRequestId());
    boolean independentlyCompleted =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .completed(f.creation().subscriptionId(), retained.lifecycleRequestId()));
    assertThat(independentlyCompleted).isTrue();
    refresh(f);
    assertThat(f.service().readCurrent(f.creation().tenantId()).receiptRequestId())
        .isNotNull()
        .isNotEqualTo(retained.lifecycleRequestId());
    int subscriptionReadsBeforeReplay = f.transport().reads;
    int invoiceReadsBeforeReplay = checkout.invoiceReads();
    assertThat(
            owner.completeSigned(
                redeliveredSuccessEvent.payload(), redeliveredSuccessEvent.signature()))
        .isEqualTo(completion);
    assertThat(f.transport().reads).isEqualTo(subscriptionReadsBeforeReplay);
    assertThat(checkout.invoiceReads()).isEqualTo(invoiceReadsBeforeReplay);
    assertThat(checkout.confirmations()).isOne();
    assertThatThrownBy(() ->
            checkout
                .provider()
                .confirm(
                    authorized,
                    () -> {
                      throw new AssertionError(
                          "Expired consent must not request a provider command claim");
                    },
                    claim -> {
                      throw new AssertionError("Expired consent must not authorize dispatch");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("consent");
    assertThat(checkout.confirmations()).isOne();
    assertThat(count(c, "subscription_first_invoice_dispatches")).isOne();
    assertThat(count(c, "subscription_first_invoice_completions")).isOne();
  }

  @Test
  void expiredConsentSuppressesProviderReadsAndDoesNotClaimAnAvailableCommand() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var dispatch =
        checkout.prepareConsent(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(dispatch.invoice().expiresAt()).isAfter(dispatch.validUntil());
    assertThat(f.clock().instant()).isBefore(dispatch.validUntil());
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();

    // Keep the original invoice within its provider lifetime while its exact consent expires.
    f.clock().advance(Duration.between(f.clock().instant(), dispatch.validUntil()).plusMillis(1));
    assertThat(f.clock().instant()).isAfter(dispatch.validUntil());
    assertThat(f.clock().instant()).isBefore(dispatch.invoice().expiresAt());
    AtomicInteger reads = new AtomicInteger();
    AtomicInteger claims = new AtomicInteger();
    StripeResponseGetter noReadTransport =
        new StripeResponseGetter() {
          @Override
          public <T extends StripeObject> T request(
              BaseAddress address,
              RequestMethod method,
              String path,
              Map<String, Object> params,
              Type type,
              RequestOptions options,
              ApiMode mode) {
            reads.incrementAndGet();
            throw new AssertionError("Expired consent must suppress all provider reads");
          }

          @Override
          public InputStream requestStream(
              BaseAddress address,
              RequestMethod method,
              String path,
              Map<String, Object> params,
              RequestOptions options,
              ApiMode mode) {
            reads.incrementAndGet();
            throw new AssertionError("Expired consent must suppress provider streams");
          }
        };
    var ordinaryClient =
        new net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient(
            new com.stripe.StripeClient(noReadTransport),
            f.clock(),
            Duration.ofMillis(250),
            Duration.ofSeconds(1));

    assertThatThrownBy(() ->
            ordinaryClient.confirm(
                dispatch,
                () -> {
                  claims.incrementAndGet();
                  throw new AssertionError("Expired consent must not request a command claim");
                },
                claim -> {
                  throw new AssertionError("Expired consent must not authorize dispatch");
                }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("consent");
    assertThat(reads).hasValue(0);
    assertThat(claims).hasValue(0);
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
  }

  @Test
  void commandClaimUsesDatabaseWallTimeAndPreservesAnUnclaimedOperation() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var dispatch =
        checkout.prepareConsent(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    // The claim accepts whole milliseconds; retain the refusal margin after conversion.
    Duration authorizationWindow =
        Duration.ofMillis(Duration.between(f.clock().instant(), dispatch.validUntil()).toMillis())
            .plusSeconds(1);
    var refused =
        c.tx()
            .execute(ignored ->
                checkout
                    .payments()
                    .claimCommand(
                        dispatch,
                        dispatch.invoice().ownerAccountId(),
                        authorizationWindow,
                        dispatch.validUntil().plusSeconds(60)));
    assertThat(refused).isNull();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(
            in(
                c,
                () ->
                    checkout
                        .payments()
                        .claimCommand(
                            dispatch,
                            dispatch.invoice().ownerAccountId(),
                            checkout.provider().confirmationTransportBudget(),
                            dispatch.validUntil().plusSeconds(60))))
        .isNotNull();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
  }

  @Test
  void shortBearerCannotSpendAnOtherwiseValidUnclaimedDispatch() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var dispatch =
        checkout.prepareConsent(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    UUID actor = dispatch.invoice().ownerAccountId();
    Duration budget = Duration.ofSeconds(31);
    var refusal =
        c.tx()
            .execute(status -> {
              Instant databaseNow =
                  c.dsl()
                      .fetchSingle("SELECT clock_timestamp()")
                      .get(0, OffsetDateTime.class)
                      .toInstant();
              Instant shortBearerExpiry = databaseNow.plusSeconds(30);
              assertThat(dispatch.validUntil()).isAfter(databaseNow.plusSeconds(60));
              assertThat(databaseNow).isBefore(shortBearerExpiry);
              var refused =
                  checkout.payments().claimCommand(dispatch, actor, budget, shortBearerExpiry);
              Instant afterRefusal =
                  c.dsl()
                      .fetchSingle("SELECT clock_timestamp()")
                      .get(0, OffsetDateTime.class)
                      .toInstant();
              assertThat(afterRefusal).isBefore(shortBearerExpiry);
              return refused;
            });
    assertThat(refusal).isNull();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    var claim =
        in(
            c,
            () -> {
              Instant databaseNow =
                  c.dsl()
                      .fetchSingle("SELECT clock_timestamp()")
                      .get(0, OffsetDateTime.class)
                      .toInstant();
              Instant sufficientBearerExpiry = databaseNow.plusSeconds(45);
              assertThat(sufficientBearerExpiry)
                  .isAfter(databaseNow.plus(budget))
                  .isBefore(dispatch.validUntil());
              return checkout
                  .payments()
                  .claimCommand(dispatch, actor, budget, sufficientBearerExpiry);
            });
    assertThat(claim).isNotNull();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void commandClaimUsesDatabaseTimeWhenFrozenApplicationClockStillHasBudget() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var dispatch =
        checkout.prepareConsent(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    Instant frozenApplicationTime = f.clock().instant();
    c.tx()
        .executeWithoutResult(status -> {
          Instant transactionStart =
              c.dsl()
                  .fetchSingle("SELECT transaction_timestamp()")
                  .get(0, OffsetDateTime.class)
                  .toInstant();
          Duration budget = null;
          Instant cutoff = null;
          for (int attempt = 0; attempt < 3; attempt++) {
            Instant databaseNow =
                c.dsl()
                    .fetchSingle("SELECT clock_timestamp()")
                    .get(0, OffsetDateTime.class)
                    .toInstant();
            Duration candidateBudget =
                Duration.ofMillis(
                    Duration.between(databaseNow.plusSeconds(10), dispatch.validUntil())
                        .toMillis());
            assertThat(candidateBudget).isGreaterThan(Duration.ZERO);
            Instant candidateCutoff = dispatch.validUntil().minus(candidateBudget);
            assertThat(transactionStart).isBefore(candidateCutoff);
            assertThat(frozenApplicationTime).isBefore(candidateCutoff);

            // Roll back the control insert without changing the transaction start timestamp.
            Object control = status.createSavepoint();
            var claim =
                checkout
                    .payments()
                    .claimCommand(
                        dispatch,
                        dispatch.invoice().ownerAccountId(),
                        candidateBudget,
                        dispatch.validUntil().plusSeconds(60));
            Instant afterControl =
                c.dsl()
                    .fetchSingle("SELECT clock_timestamp()")
                    .get(0, OffsetDateTime.class)
                    .toInstant();
            status.rollbackToSavepoint(control);
            status.releaseSavepoint(control);
            if (claim != null) {
              budget = candidateBudget;
              cutoff = candidateCutoff;
              break;
            }
            assertThat(afterControl)
                .as("a refused control claim must have exhausted its database-time budget")
                .isAfterOrEqualTo(candidateCutoff);
          }
          assertThat(cutoff).as("successful pre-cutoff control claim").isNotNull();

          c.dsl().execute("SET LOCAL statement_timeout = '20s'");
          c.dsl()
              .execute(
                  "SELECT pg_sleep_until(?::timestamptz)",
                  cutoff.plusMillis(20).atOffset(ZoneOffset.UTC));
          var afterWait = c.dsl().fetchSingle("SELECT transaction_timestamp(), clock_timestamp()");
          assertThat(afterWait.get(0, OffsetDateTime.class).toInstant())
              .isEqualTo(transactionStart);
          assertThat(afterWait.get(1, OffsetDateTime.class).toInstant()).isAfter(cutoff);
          assertThat(f.clock().instant()).isEqualTo(frozenApplicationTime);
          assertThat(
                  checkout
                      .payments()
                      .claimCommand(
                          dispatch,
                          dispatch.invoice().ownerAccountId(),
                          budget,
                          dispatch.validUntil().plusSeconds(60)))
              .isNull();
        });
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
  }

  @Test
  void renewalBeforeFinalDispatchAuthorizationKeepsTheOriginalClaimHeld() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var dispatch =
        checkout.prepareConsent(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);

    assertThatThrownBy(() ->
            checkout
                .provider()
                .confirm(
                    dispatch,
                    () ->
                        in(
                            c,
                            () ->
                                checkout
                                    .payments()
                                    .claimCommand(
                                        dispatch,
                                        dispatch.invoice().ownerAccountId(),
                                        checkout.provider().confirmationTransportBudget(),
                                        dispatch.validUntil().plusSeconds(60))),
                    claimToAuthorize -> {
                      checkout.renewConsent(
                          dispatch, CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
                      return checkout.authorizeProviderDispatch(dispatch, claimToAuthorize);
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count(c, "subscription_first_invoice_authorizations")).isEqualTo(2);
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void linkedCheckoutWithoutSignedSuccessCannotStartLifecycleReconciliation() throws Exception {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var confirmation = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(count(c, "subscription_first_invoice_confirmations")).isOne();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    var before = firstInvoiceImage(c);
    var reads = f.transport().reads;

    assertThatThrownBy(() ->
            f.service()
                .reconcile(
                    confirmation.lifecycleRequestId(),
                    f.creation().requestId(),
                    confirmation.expectedRowVersion(),
                    f.providerId(),
                    null))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
        .hasMessageContaining("signed first");

    assertThat(f.transport().reads).isEqualTo(reads);
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "account_authority_outbox_events")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get(0))
        .isNull();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void paidFirstInvoiceWithCanceledProviderKeepsCustodyAndRecordsOperatorWork(
      boolean effectiveCancellation) throws Exception {
    Context c = context("1041");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            custodyRoot);
    var paid = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    f.transport().json =
        effectiveCancellation
            ? response(f, "active")
                .replace(
                    "\"cancel_at\":null", "\"cancel_at\":" + f.clock().instant().getEpochSecond())
            : response(f, "canceled");
    var owner =
        new net.firedevops.firemud.accountservice.service.session
            .AccountHostingFirstInvoicePaymentService(
            mock(
                net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                    .class),
            mock(
                net.firedevops.firemud.accountservice.service.session
                    .AccountRecentReauthenticationService.class),
            checkout.payments(),
            new StripeEventInboxRepository(c.dsl()),
            checkout.provider(),
            checkout.verifier(),
            f.service(),
            new DataSourceTransactionManager(c.source()));
    var signed = checkout.signedSuccess();
    var result = owner.completeSigned(signed.payload(), signed.signature());
    if (effectiveCancellation) {
      assertThat(result.state()).isEqualTo("RECONCILING");
      assertThat(result.reason()).isEqualTo("TERMINAL_CANCELLATION_UNCONFIRMED");
      assertThat(count(c, "subscription_lifecycle_operator_outbox")).isZero();
      assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
      assertThat(count(c, "subscription_first_invoice_completions")).isZero();
      f.transport().json = response(f, "canceled");
    } else {
      assertThat(result.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    }
    assertThat(result.requestId()).isEqualTo(paid.requestId());

    f.clock().advance(Duration.ofSeconds(1));
    var redelivery = checkout.signedSuccess();
    assertThat(redelivery.payload()).isEqualTo(signed.payload());
    var confirmed = owner.completeSigned(redelivery.payload(), redelivery.signature());
    assertThat(confirmed.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(confirmed.requestId()).isEqualTo(paid.requestId());
    assertThat(confirmed.reason()).isEqualTo("PAID_FIRST_INVOICE_PROVIDER_CANCELED");
    assertThat(owner.completeSigned(redelivery.payload(), redelivery.signature()))
        .isEqualTo(confirmed);
    assertThat(checkout.confirmations()).isOne();
    assertThat(count(c, "subscription_lifecycle_operator_outbox")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT reason FROM subscription_lifecycle_operator_outbox WHERE request_id = ?",
                    paid.lifecycleRequestId())
                .get("reason", String.class))
        .isEqualTo("PAID_FIRST_INVOICE_PROVIDER_CANCELED");
    var held =
        one(
            c,
            "SELECT s.status, w.phase, r.released_at FROM subscription s "
                + "JOIN subscription_provisioning_work w USING (subscription_id) "
                + "JOIN subscription_instrument_reservations r USING (subscription_id) "
                + "WHERE s.subscription_id = ?",
            paid.invoice().subscriptionId());
    assertThat(held.get("status", String.class)).isEqualTo("provisioning");
    assertThat(held.get("phase", String.class)).isEqualTo("AWAITING_PAYMENT");
    assertThat(held.get("released_at")).isNull();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();

    long failedVersion =
        one(
                c,
                "SELECT row_version FROM subscription_lifecycle_operations WHERE request_id = ?",
                paid.lifecycleRequestId())
            .get(0, Long.class);
    long currentVersion =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    var request =
        new Request(
            UUID.randomUUID(),
            paid.lifecycleRequestId(),
            f.creation().requestId(),
            paid.invoice().subscriptionId(),
            f.creation().tenantId(),
            failedVersion,
            currentVersion,
            f.creation().owner().accountUuid(),
            UUID.randomUUID(),
            "a".repeat(64),
            UUID.randomUUID(),
            "Audited synthetic paid cancellation");
    var prepared = in(c, () -> f.owner().prepareTerminalResolution(request));
    var canceledObservation = f.observer().observe(prepared.binding());
    var resolved =
        in(
            c,
            () ->
                f.owner()
                    .applyTerminalResolution(
                        prepared,
                        canceledObservation,
                        target ->
                            new AuthorizedActor(
                                request.actorAccountId(),
                                request.controlUiIssuanceOperationId(),
                                request.controlUiTokenHash(),
                                f.clock().instant())));
    assertThat(resolved.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get(0))
        .isNotNull();
    assertThat(
            one(
                    c,
                    "SELECT status FROM subscription_lifecycle_receipts WHERE request_id = ?",
                    request.resolutionRequestId())
                .get(0, String.class))
        .isEqualTo("canceled");
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();

    int readsBeforeReplay = f.transport().reads;
    int invoiceReadsBeforeReplay = checkout.invoiceReads();
    var stableReplay = owner.completeSigned(redelivery.payload(), redelivery.signature());
    assertThat(f.transport().reads).isEqualTo(readsBeforeReplay);
    assertThat(checkout.invoiceReads()).isEqualTo(invoiceReadsBeforeReplay);
    assertThat(stableReplay.state()).isEqualTo("CANCELED");
    assertThat(stableReplay.requestId()).isEqualTo(paid.requestId());
    var successor = replaceCanceledSubscription(f, request);
    assertThat(successor.subscriptionId()).isNotEqualTo(paid.invoice().subscriptionId());
    int readsAfterReplacement = f.transport().reads;
    int invoiceReadsAfterReplacement = checkout.invoiceReads();
    assertThat(owner.completeSigned(redelivery.payload(), redelivery.signature()))
        .isEqualTo(stableReplay);
    assertThat(f.transport().reads).isEqualTo(readsAfterReplacement);
    assertThat(checkout.invoiceReads()).isEqualTo(invoiceReadsAfterReplacement);
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
    assertThat(checkout.confirmations()).isOne();
  }

  @Test
  void trialUsesRetainedQuoteWithoutTodaysCatalogAndSqlShapedRowsAloneNeverAuthorize() {
    Context c = context("1041");
    Fixture f = fixture(c);
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    assertThat(f.transport().reads).isZero();
    f.transport().json = response(f, "trialing");
    var emptyCatalogRepository =
        new AccountSubscriptionIntentRepository(c.dsl(), new AccountHostingPlanCatalog(List.of()));
    var owner = owner(c, f.clock(), emptyCatalogRepository);
    var service = service(c, owner, f.transport(), f.clock());
    var claim = paidClaim(f);
    assertThat(
            service
                .reconcile(
                    claim.lifecycleRequestId(),
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(
            in(
                c,
                () ->
                    new AccountHostingFirstInvoicePaymentRepository(c.dsl(), c.intents(), f.clock())
                        .completed(f.creation().subscriptionId(), claim.lifecycleRequestId())))
        .isTrue();
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    var firstReceipt =
        one(
            c,
            "SELECT status, plan_quote_digest FROM subscription_lifecycle_receipts WHERE request_id = ?",
            claim.lifecycleRequestId());
    assertThat(firstReceipt.get("status", String.class)).isEqualTo("trialing");
    assertThat(firstReceipt.get("plan_quote_digest", String.class))
        .isEqualTo(f.creation().planQuote().digest());
    assertThat(service.readCurrent(f.creation().tenantId()).subscriptionStatus())
        .isEqualTo(Status.TRIALING);
    assertThat(service.readCurrent(f.creation().tenantId()).current().planQuote())
        .isEqualTo(f.creation().planQuote());
    assertSqlState(
        "23514",
        () -> c.setup().execute("UPDATE subscription_lifecycle_receipts SET status = 'active'"));
    assertSqlState(
        "23514",
        () ->
            c.setup().execute("UPDATE subscription_lifecycle_observations SET payload = payload"));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription SET plan_quote_digest = ?, row_version = row_version + 1 WHERE subscription_id = ?",
                    "sha256:" + "f".repeat(64),
                    f.creation().subscriptionId()));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE billing_customer SET provider_customer_id = 'cus_wrong', row_version = row_version + 1 WHERE account_uuid = ?",
                    f.creation().owner().accountUuid()));
  }

  @Test
  void rawSqlActiveMappingWithoutGenuineClaimAndReceiptCannotBecomeAReadOrLifecycleSource() {
    Context c = context("1041");
    Fixture f = fixture(c);
    assertSqlState(
        "23514",
        "Canonical provisioning provider mapping requires the exact live dispatch claim",
        "canonical_provisioning_dispatch_claim_custody",
        () ->
            c.dsl()
                .execute(
                    "INSERT INTO subscription_provider_history (provider_subscription_id, subscription_id, operation_kind, request_id, "
                        + "provider_operation_id, role, effective_at, evidence_digest) VALUES (?, ?, 'SUBSCRIPTION_PROVISIONING', ?, ?, 'canonical', ?::timestamptz, ?)",
                    f.providerId(),
                    f.creation().subscriptionId(),
                    f.creation().requestId(),
                    f.creation().subscriptionProvisioningRequestId(),
                    f.clock().instant().atOffset(ZoneOffset.UTC),
                    DIGEST));
    assertThat(c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().status())
        .isEqualTo("pending");
    assertThat(count(c, "subscription_provider_history")).isZero();
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    assertThatThrownBy(() ->
            f.service()
                .reconcile(UUID.randomUUID(), f.creation().requestId(), 1, f.providerId(), null))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    assertThat(f.transport().reads).isZero();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "account_tenant_authority_source_records")).isZero();
  }

  @Test
  void hostingExtendsExistingDemoStreamsWithoutRewritingOrReinterpretingDemoEvidence() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var identity = new FreshTenantIdentityAssociationRepository(c.dsl(), "prod");
    var generations = new AccountAuthorityGenerationRepository(c.dsl());
    var billing = new AccountTenantEntitlementOutboxRepository(c.dsl());
    var events =
        new AccountTenantAuthorityEventRepository(
            c.dsl(), new AccountAuthorityOutboxRepository(c.dsl()), billing, identity, generations);
    var demo =
        new AccountDemoTenantEntitlementRepository(c.dsl(), identity, generations, billing, events);
    var source = in(c, () -> identity.read(f.creation().tenantId()).orElseThrow());
    var demoRequest =
        new DemoTenantEntitlementRequest(
            UUID.randomUUID(),
            source.canonicalTenantId(),
            source.creationRequestId(),
            source.requestDigest(),
            null,
            null,
            null,
            true,
            true,
            true,
            true,
            new DemoTenantEntitlementRequest.Quotas(5, 1, 1024));
    in(c, () -> demo.provision(demoRequest, source));
    var demoRow =
        one(
            c,
            "SELECT row_to_json(e)::text AS value, xmin::text AS xmin FROM account_demo_tenant_entitlements e WHERE tenant_uuid = ?",
            source.canonicalTenantId());
    byte[] demoEvent =
        one(
                c,
                "SELECT payload FROM account_tenant_entitlement_outbox_events WHERE tenant_uuid = ? AND tenant_billing_sequence = 1",
                source.canonicalTenantId())
            .get("payload", byte[].class);
    var authorityStreamKeys =
        c.setup()
            .fetch(
                "SELECT outbox_stream_key FROM account_authority_outbox_streams ORDER BY outbox_stream_key")
            .getValues(0, String.class);
    activate(f);
    var current = f.service().readCurrent(source.canonicalTenantId());
    assertThat(current.entitlementVersion()).isEqualTo(2);
    assertThat(current.tenantBillingSequence()).isEqualTo(2);
    assertThat(current.tenantAuthorityEvent().tenantAuthorityGeneration()).isEqualTo(3);
    assertThat(current.subscriptionStatus()).isEqualTo(Status.ACTIVE);
    assertThat(
            one(
                c,
                "SELECT row_to_json(e)::text AS value, xmin::text AS xmin FROM account_demo_tenant_entitlements e WHERE tenant_uuid = ?",
                source.canonicalTenantId()))
        .isEqualTo(demoRow);
    assertThat(
            one(
                    c,
                    "SELECT payload FROM account_tenant_entitlement_outbox_events WHERE tenant_uuid = ? AND tenant_billing_sequence = 1",
                    source.canonicalTenantId())
                .get("payload", byte[].class))
        .isEqualTo(demoEvent);
    assertThat(count(c, "account_tenant_entitlement_outbox_streams")).isOne();
    assertThat(
            c.setup()
                .fetch(
                    "SELECT outbox_stream_key FROM account_authority_outbox_streams ORDER BY outbox_stream_key")
                .getValues(0, String.class))
        .containsExactlyElementsOf(authorityStreamKeys);
    assertThat(
            one(
                    c,
                    "SELECT last_sequence FROM account_authority_outbox_streams WHERE outbox_stream_key = ?",
                    TenantAuthorityEventV1Codec.streamKey(source.canonicalTenantId()))
                .get("last_sequence", Long.class))
        .isEqualTo(current.tenantAuthorityEvent().outboxSequence());
    assertThat(count(c, "account_tenant_authority_source_records")).isOne();
  }

  @Test
  void concurrentSameRequestObservesOneInflightOwnerAndReplaysOneCommittedTransition()
      throws Exception {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    UUID request = claim.lifecycleRequestId();
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch completeRead = new CountDownLatch(1);
    f.transport().duringRead =
        () -> {
          reading.countDown();
          await(completeRead);
        };
    var executor = Executors.newSingleThreadExecutor();
    try {
      var winner =
          executor.submit(() ->
              f.service()
                  .reconcile(
                      request,
                      f.creation().requestId(),
                      claim.expectedRowVersion(),
                      f.providerId(),
                      null));
      assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(
              f.service()
                  .reconcile(
                      request,
                      f.creation().requestId(),
                      claim.expectedRowVersion(),
                      f.providerId(),
                      null)
                  .outcome())
          .isEqualTo(Outcome.RECONCILING);
      completeRead.countDown();
      var committed = winner.get(10, TimeUnit.SECONDS);
      assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
      assertThat(
              f.service()
                  .reconcile(
                      request,
                      f.creation().requestId(),
                      claim.expectedRowVersion(),
                      f.providerId(),
                      null))
          .isEqualTo(committed);
      assertThat(f.transport().reads).isOne();
      assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
      assertThat(count(c, "subscription_provider_history")).isOne();
    } finally {
      completeRead.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void providerIdMetadataCustomerInstrumentPriceQuantityAndUnknownStatusesCannotBecomeAuthority() {
    Context c = context("1041");
    for (String mismatch :
        List.of("id", "metadata", "customer", "instrument", "price", "quantity", "unknown")) {
      Fixture f = fixture(c);
      var claim = claim(f);
      String json = response(f, "active");
      f.transport().json =
          switch (mismatch) {
            case "id" -> json.replace(f.providerId(), "sub_wrong");
            case "metadata" ->
                json.replace(
                    f.creation().subscriptionProvisioningRequestId().toString(),
                    UUID.randomUUID().toString());
            case "customer" -> json.replace(f.creation().providerCustomerId(), "cus_wrong");
            case "instrument" -> json.replace(f.instrument().providerPaymentMethodId(), "pm_wrong");
            case "price" -> json.replace(f.creation().planQuote().providerPriceId(), "price_wrong");
            case "quantity" -> json.replace("\"quantity\":1", "\"quantity\":2");
            default -> json.replace("\"active\"", "\"unrecognized_status\"");
          };
      UUID request = UUID.randomUUID();
      assertThat(
              f.service()
                  .reconcile(
                      request, f.creation().requestId(), 2, f.providerId(), claim.attemptId())
                  .outcome())
          .as(mismatch)
          .isEqualTo(Outcome.RECONCILING);
      assertThat(
              one(
                      c,
                      "SELECT state FROM subscription_lifecycle_operations WHERE request_id = ?",
                      request)
                  .get("state", String.class))
          .isEqualTo("PENDING");
      assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
          .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
      assertThat(
              one(
                      c,
                      "SELECT provider_subscription_id FROM subscription WHERE subscription_id = ?",
                      f.creation().subscriptionId())
                  .get("provider_subscription_id"))
          .isNull();
    }
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_provider_history")).isZero();
    assertThat(count(c, "account_tenant_entitlement_outbox_events")).isZero();
  }

  @Test
  void providerExceptionIsNotAbsenceAndSameRequestRecoversWithoutAnotherProviderIdentity() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    UUID request = claim.lifecycleRequestId();
    f.transport().failure = mock(StripeException.class);
    assertThat(
            f.service()
                .reconcile(
                    request,
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    f.transport().failure = null;
    f.clock().advance(Duration.ofSeconds(2));
    assertThat(
            f.service()
                .reconcile(
                    request,
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(count(c, "subscription_create_operations")).isOne();
    assertThat(count(c, "subscription_create_provider_identities")).isEqualTo(2);
    assertThat(count(c, "subscription_lifecycle_attempts")).isEqualTo(2);
    assertThat(f.service().readCurrent(f.creation().tenantId()).allowPublicJoin()).isTrue();
  }

  @Test
  void walletDisplayAdvanceDuringSdkReadPreservesBindingAndStaleRowOwnerInputsRejectBeforeRead() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    assertThatThrownBy(() ->
            f.service()
                .reconcile(
                    claim.lifecycleRequestId(),
                    f.creation().requestId(),
                    claim.expectedRowVersion() - 1,
                    f.providerId(),
                    null))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
        .hasMessage("Pending claim owner/customer/instrument/subscription fence rejected");
    assertThat(f.transport().reads).isZero();
    var wrongOwner =
        new AccountSubscriptionCreateRequest(
            UUID.randomUUID(),
            f.creation().tenantId(),
            new OwnerFence(
                f.creation().owner().accountUuid(),
                f.creation().owner().version() + 1,
                UUID.randomUUID()),
            f.creation().planCode(),
            f.creation().paymentInstrumentId(),
            f.creation().reservedInstrumentVersion(),
            new ProducerEvidence(f.creation().owner().accountUuid(), UUID.randomUUID(), DIGEST),
            null);
    assertThatThrownBy(() -> c.tx().execute(s -> c.intents().retainPending(wrongOwner)))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    f.transport().duringRead =
        () ->
            in(
                c,
                () ->
                    new AccountPaymentInstrumentRepository(c.dsl())
                        .recordAvailability(
                            new AccountPaymentInstrumentRepository.AvailabilityObservation(
                                UUID.randomUUID(),
                                f.instrument().instrumentUuid(),
                                f.creation().owner().accountUuid(),
                                1L,
                                AccountPaymentInstrumentRecord.State.ATTACHABLE,
                                new AccountPaymentInstrumentRecord.DisplayMetadata(
                                    "visa", "4242", 12, 2031),
                                DIGEST)));
    assertThat(
            f.service()
                .reconcile(
                    claim.lifecycleRequestId(),
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(
            new AccountPaymentInstrumentRepository(c.dsl())
                .findByOwner(f.creation().owner().accountUuid(), f.instrument().instrumentUuid())
                .orElseThrow()
                .rowVersion())
        .isEqualTo(2L);
    assertThat(
            c.intents()
                .findCurrentByTenant(f.creation().tenantId())
                .orElseThrow()
                .reservedInstrumentVersion())
        .isEqualTo(1L);
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "account_tenant_entitlement_outbox_events")).isOne();
    assertThat(count(c, "account_tenant_authority_source_records")).isOne();
    assertThat(f.service().readCurrent(f.creation().tenantId()).subscriptionStatus())
        .isEqualTo(Status.ACTIVE);
  }

  @Test
  void
      deferredSqlFailureRollsBackMappingObservationReceiptGenerationAndBothEventsThenRetryRecovers() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = paidClaim(f);
    UUID request = claim.lifecycleRequestId();
    var prepared =
        in(
            c,
            () ->
                f.owner()
                    .prepare(
                        request,
                        f.creation().requestId(),
                        claim.expectedRowVersion(),
                        f.providerId(),
                        null));
    var actualSdk = f.observer().observe(prepared.binding());
    var mappingBefore =
        c.setup()
            .fetch(
                "SELECT row_to_json(h)::text AS value, xmin::text AS xmin FROM subscription_provider_history h")
            .intoMaps();
    assertSqlState(
        "23514",
        () ->
            c.tx()
                .executeWithoutResult(s -> {
                  assertThat(f.owner().apply(prepared, actualSdk).outcome())
                      .isEqualTo(Outcome.COMMITTED);
                  var sameTransactionFence = f.owner().prepareCurrentRead(f.creation().tenantId());
                  assertThat(
                          f.owner().readCurrent(sameTransactionFence, actualSdk).allowPublicJoin())
                      .isTrue();
                  // A real monotonic generation advance without its source event must fail at
                  // transaction
                  // completion, after the lifecycle owner's ordinary writes and exact readback
                  // have executed.
                  c.dsl()
                      .execute(
                          "UPDATE account_authority_generations SET generation = generation + 1, source_version = source_version + 1 "
                              + "WHERE scope_kind = 'TENANT' AND tenant_uuid = ?",
                          f.creation().tenantId());
                }));
    for (String table :
        List.of(
            "subscription_lifecycle_observations",
            "subscription_lifecycle_receipts",
            "account_tenant_entitlement_outbox_events",
            "account_authority_outbox_events",
            "account_tenant_authority_source_records")) {
      assertThat(count(c, table)).as(table).isZero();
    }
    assertThat(count(c, "subscription_provider_history")).isOne();
    assertThat(
            c.setup()
                .fetch(
                    "SELECT row_to_json(h)::text AS value, xmin::text AS xmin FROM subscription_provider_history h")
                .intoMaps())
        .isEqualTo(mappingBefore);
    assertThat(
            one(
                    c,
                    "SELECT count(*) FROM account_audit_outbox WHERE event_type = 'HOSTING_FIRST_INVOICE_COMPLETED'")
                .get(0, Long.class))
        .isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT generation FROM account_authority_generations WHERE scope_kind = 'TENANT' AND tenant_uuid = ?",
                    f.creation().tenantId())
                .get("generation", Long.class))
        .isOne();
    assertThat(
            one(
                    c,
                    "SELECT state FROM subscription_lifecycle_operations WHERE request_id = ?",
                    request)
                .get("state", String.class))
        .isEqualTo("PENDING");
    f.clock().advance(Duration.ofSeconds(12));
    assertThat(
            f.service()
                .reconcile(
                    request,
                    f.creation().requestId(),
                    claim.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(f.service().readCurrent(f.creation().tenantId()).tenantBillingSequence()).isOne();
  }

  @Test
  void databaseGuardRejectsUnauditedOwnerUpdateDuringSdkTransport() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = claim(f);
    // The actual database refuses an unaudited transfer. Preserve that guard rather than
    // manufacturing an owner change that this source boundary cannot legitimately produce.
    f.transport().duringRead =
        () ->
            c.tx()
                .executeWithoutResult(s ->
                    c.dsl()
                        .execute(
                            "UPDATE account_tenant_billing_owners SET owner_version = owner_version + 1, owner_generation = ? WHERE tenant_uuid = ?",
                            UUID.randomUUID(),
                            f.creation().tenantId()));
    UUID reconciliationRequest = UUID.randomUUID();
    assertSqlState(
        "23514",
        () ->
            f.service()
                .reconcile(
                    reconciliationRequest,
                    f.creation().requestId(),
                    2,
                    f.providerId(),
                    claim.attemptId()));
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_provider_history")).isZero();
    assertThat(count(c, "account_authority_outbox_events")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT state FROM subscription_lifecycle_operations WHERE request_id = ?",
                    reconciliationRequest)
                .get("state", String.class))
        .isEqualTo("PENDING");
    assertThat(
            one(
                    c,
                    "SELECT lifecycle_inflight_request_id FROM subscription WHERE subscription_id = ?",
                    f.creation().subscriptionId())
                .get("lifecycle_inflight_request_id", UUID.class))
        .isEqualTo(reconciliationRequest);
    assertThat(
            one(
                    c,
                    "SELECT current_receipt_request_id FROM subscription WHERE subscription_id = ?",
                    f.creation().subscriptionId())
                .get("current_receipt_request_id", UUID.class))
        .isNull();
    assertThat(
            one(
                    c,
                    "SELECT owner_version FROM account_tenant_billing_owners WHERE tenant_uuid = ?",
                    f.creation().tenantId())
                .get("owner_version", Long.class))
        .isEqualTo(f.creation().owner().version());
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
  }

  @Test
  void realInitialCanceledEvidenceRetiresOnlyItsHoldAndCommittedReceiptCannotBeDetached() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var canceled = commitInitialProviderCancellation(f);
    assertThat(
            one(
                    c,
                    "SELECT current_receipt_request_id FROM subscription WHERE subscription_id = ?",
                    f.creation().subscriptionId())
                .get("current_receipt_request_id", UUID.class))
        .isEqualTo(canceled.requestId());
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(f.service().readCurrent(f.creation().tenantId()).gameplayAvailable()).isFalse();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNotNull();
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription SET current_receipt_request_id = NULL, row_version = row_version + 1 WHERE subscription_id = ?",
                    f.creation().subscriptionId()));
    assertThat(f.service().readCurrent(f.creation().tenantId()).subscriptionStatus())
        .isEqualTo(Status.CANCELED);
  }

  @Test
  void freshReadsBeyondObservationAgePreserveCommittedReceiptAndAuthorityUntilRealPeriodEnd() {
    for (String status : List.of("active", "trialing")) {
      Context c = context("1041");
      Fixture f = fixture(c);
      f.transport().json = response(f, status);
      activate(f);
      long checkpoints = 1;
      assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
      var receipt =
          one(
              c,
              "SELECT row_to_json(r)::text AS value, xmin::text AS xmin FROM subscription_lifecycle_receipts r WHERE request_id = (SELECT current_receipt_request_id FROM subscription)");
      var authority =
          one(
              c,
              "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_tenant_authority_source_records a");
      Instant periodEnd = Instant.ofEpochSecond(f.creation().createdAt().getEpochSecond() + 3600);
      assertThat(
              one(
                      c,
                      "SELECT valid_until FROM subscription_lifecycle_receipts WHERE request_id = (SELECT current_receipt_request_id FROM subscription)")
                  .get(0, java.time.OffsetDateTime.class)
                  .toInstant())
          .isEqualTo(periodEnd);
      int reads = f.transport().reads;
      for (int laterRead = 1; laterRead <= 2; laterRead++) {
        f.clock().advance(Duration.ofSeconds(30));
        var current = f.service().readCurrent(f.creation().tenantId());
        assertThat(current.gameplayAvailable()).isTrue();
        assertThat(current.subscriptionStatus())
            .isEqualTo("trialing".equals(status) ? Status.TRIALING : Status.ACTIVE);
        assertThat(current.validUntil()).isEqualTo(f.clock().instant().plusSeconds(15));
        assertThat(current.tenantBillingSequence()).isEqualTo(checkpoints);
        assertThat(current.tenantAuthorityEvent().tenantAuthorityGeneration())
            .isEqualTo(checkpoints + 1);
        assertThat(f.transport().reads).isEqualTo(reads + laterRead);
        assertThat(
                one(
                    c,
                    "SELECT row_to_json(r)::text AS value, xmin::text AS xmin FROM subscription_lifecycle_receipts r WHERE request_id = (SELECT current_receipt_request_id FROM subscription)"))
            .isEqualTo(receipt);
        assertThat(
                one(
                    c,
                    "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_tenant_authority_source_records a"))
            .isEqualTo(authority);
        assertThat(count(c, "account_tenant_entitlement_outbox_events")).isEqualTo(checkpoints);
        assertThat(count(c, "account_authority_outbox_events")).isEqualTo(checkpoints);
      }
      f.clock().advance(Duration.between(f.clock().instant(), periodEnd));
      int beforeExpiredRead = f.transport().reads;
      assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
          .isInstanceOf(
              AccountHostingSubscriptionLifecycleService.EntitlementUnavailableException.class)
          .hasMessageContaining("ENTITLEMENT_UNAVAILABLE")
          .cause()
          .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
          .hasMessageContaining("current receipt is expired");
      assertThat(f.transport().reads).isEqualTo(beforeExpiredRead);
      assertThat(count(c, "subscription_lifecycle_receipts")).isEqualTo(checkpoints);
    }
  }

  @Test
  void canceledReceiptsReturnFreshNegativeProjectionAfterOriginalObservationAgeWithoutMutation() {
    for (boolean providerCanceled : new boolean[] {true, false}) {
      Context c = context("1041");
      Fixture f = fixture(c);
      int checkpoints;
      if (providerCanceled) {
        commitInitialProviderCancellation(f);
        checkpoints = 1;
      } else {
        activate(f);
        assertThat(f.service().readCurrent(f.creation().tenantId()).gameplayAvailable()).isTrue();
        Instant cancellation =
            Instant.ofEpochSecond(f.clock().instant().plusSeconds(2).getEpochSecond());
        f.transport().json =
            response(f, "active")
                .replace("\"cancel_at\":null", "\"cancel_at\":" + cancellation.getEpochSecond());
        refresh(f);
        f.clock().advance(Duration.between(f.clock().instant(), cancellation));
        refresh(f);
        checkpoints = 3;
      }
      String originalFacts = f.transport().json;
      String receiptRows =
          "SELECT row_to_json(r)::text AS value, xmin::text AS xmin FROM subscription_lifecycle_receipts r ORDER BY request_id";
      String authorityRow =
          "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_tenant_authority_source_records a WHERE tenant_uuid = ?";
      var receipts = c.setup().fetch(receiptRows).intoMaps();
      var authority = one(c, authorityRow, f.creation().tenantId());
      for (int laterRead = 0; laterRead < 2; laterRead++) {
        f.clock().advance(Duration.ofSeconds(30));
        var canceled = f.service().readCurrent(f.creation().tenantId());
        assertThat(canceled.subscriptionStatus()).isEqualTo(Status.CANCELED);
        assertThat(canceled.gameplayAvailable()).isFalse();
        assertThat(canceled.allowPublicJoin()).isFalse();
        assertThat(canceled.allowNewGameplayBindings()).isFalse();
        assertThat(canceled.allowNewInstanceStarts()).isFalse();
        assertThat(canceled.validUntil()).isEqualTo(f.clock().instant().plusSeconds(15));
        assertThat(canceled.tenantBillingSequence()).isEqualTo(checkpoints);
      }
      // An aged terminal receipt is not permission to turn unknown or changed facts into denial.
      f.transport().duringRead = () -> f.clock().advance(Duration.ofSeconds(15));
      assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
          .isInstanceOf(
              AccountHostingSubscriptionLifecycleService.EntitlementUnavailableException.class);
      f.transport().json = response(f, "active");
      assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
          .isInstanceOf(
              AccountHostingSubscriptionLifecycleService.EntitlementUnavailableException.class);
      f.transport().json = originalFacts;
      assertThat(f.service().readCurrent(f.creation().tenantId()).gameplayAvailable()).isFalse();
      assertThat(c.setup().fetch(receiptRows).intoMaps()).isEqualTo(receipts);
      assertThat(one(c, authorityRow, f.creation().tenantId())).isEqualTo(authority);
      assertThat(count(c, "account_tenant_entitlement_outbox_events")).isEqualTo(checkpoints);
      assertThat(count(c, "account_authority_outbox_events")).isEqualTo(checkpoints);
      assertThat(count(c, "subscription_lifecycle_receipts")).isEqualTo(checkpoints);
      assertThat(count(c, "subscription_provider_terminal_resolutions"))
          .isEqualTo(providerCanceled ? 1 : 0);
    }
  }

  @Test
  void inFlightAndStaleObservationOrChangedSdkFactsNeverRefreshAnOldPositiveSnapshot() {
    Context c = context("1041");
    Fixture f = fixture(c);
    activate(f);
    var fence = in(c, () -> f.owner().prepareCurrentRead(f.creation().tenantId()));
    f.transport().json = response(f, "past_due");
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    f.transport().json = response(f, "active");
    f.clock().advance(Duration.ofSeconds(15));
    assertThat(f.service().readCurrent(f.creation().tenantId()).allowPublicJoin()).isTrue();
    f.transport().duringRead = () -> f.clock().advance(Duration.ofSeconds(15));
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    assertThat(f.service().readCurrent(f.creation().tenantId()).allowPublicJoin()).isTrue();
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "account_tenant_entitlement_outbox_events")).isOne();
    assertThat(count(c, "account_authority_outbox_events")).isOne();
    long currentVersion =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    var prepared =
        in(
            c,
            () ->
                f.owner()
                    .prepare(
                        UUID.randomUUID(),
                        f.creation().requestId(),
                        currentVersion,
                        f.providerId(),
                        null));
    var actualSdk = f.observer().observe(prepared.binding());
    assertThatThrownBy(() -> in(c, () -> f.owner().readCurrent(fence, actualSdk)))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    in(c, () -> f.owner().apply(prepared, actualSdk));
    assertThat(f.service().readCurrent(f.creation().tenantId()).tenantBillingSequence())
        .isEqualTo(2);
  }

  @Test
  void unchangedInvalidEvidenceExhaustsFrozenStallBudgetOnceAndNeverReleasesBillingWork() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = claim(f);
    UUID request = UUID.randomUUID();
    f.transport().json = response(f, "active").replace("price_controlled", "price_wrong");
    AccountHostingSubscriptionLifecycleRepository.TransitionResult firstTerminal = null;
    for (int attempt = 1; attempt <= 3; attempt++) {
      var result =
          f.service()
              .reconcile(request, f.creation().requestId(), 2, f.providerId(), claim.attemptId());
      assertThat(result.outcome())
          .isEqualTo(attempt == 3 ? Outcome.TERMINAL_FAILURE : Outcome.RECONCILING);
      if (attempt == 3) firstTerminal = result;
      f.clock().advance(Duration.ofSeconds(2));
    }
    int reads = f.transport().reads;
    var terminal = Objects.requireNonNull(firstTerminal);
    assertThat(terminal.reason()).isEqualTo("ATTEMPT_OR_STALL_BUDGET");
    long observationCount =
        one(
                c,
                "SELECT count(*) AS observations FROM subscription_lifecycle_observations WHERE"
                    + " request_id = ?",
                request)
            .get("observations", Long.class);
    String observationSql =
        """
        SELECT raw_status, mapping_reason, payload,
               payload::jsonb->>'kind' AS evidence_kind, payload::jsonb->>'reason' AS evidence_reason
        FROM (
            SELECT raw_status, mapping_reason, convert_from(payload, 'UTF8') AS payload
            FROM subscription_lifecycle_observations
            WHERE request_id = ?
            ORDER BY observed_at DESC
            LIMIT 1
        ) retained
        """;
    var retainedObservation = one(c, observationSql, request);
    assertThat(retainedObservation.get("mapping_reason", String.class))
        .isEqualTo("PROVIDER_UNRESOLVED");
    assertThat(retainedObservation.get("evidence_kind", String.class)).isEqualTo("SDK_INVALID");
    assertThat(retainedObservation.get("evidence_reason", String.class))
        .isEqualTo("PRICE_ID_MISMATCH");
    var replay =
        f.service()
            .reconcile(request, f.creation().requestId(), 2, f.providerId(), claim.attemptId());
    assertThat(replay).isEqualTo(terminal);
    assertThat(replay.reason()).isEqualTo("ATTEMPT_OR_STALL_BUDGET");
    assertThat(f.transport().reads).isEqualTo(reads);
    assertThat(
            one(
                    c,
                    "SELECT count(*) AS observations FROM subscription_lifecycle_observations WHERE"
                        + " request_id = ?",
                    request)
                .get("observations", Long.class))
        .isEqualTo(observationCount);
    assertThat(one(c, observationSql, request)).isEqualTo(retainedObservation);
    assertThat(count(c, "subscription_lifecycle_operator_outbox")).isOne();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
  }

  @Test
  void firstPastDueObservationWithoutRetainedRecoveryOriginStaysUnresolvedAndHoldsReservation() {
    Context c = context("1041");
    Fixture f = fixture(c);
    activate(f);
    var receipt =
        one(
            c,
            "SELECT row_to_json(r)::text AS value, xmin::text AS xmin, past_due_since FROM subscription_lifecycle_receipts r");
    assertThat(receipt.get("past_due_since")).isNull();
    var authority =
        one(
            c,
            "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_tenant_authority_source_records a");
    var generations =
        c.setup()
            .fetch(
                "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_authority_generations a")
            .intoMaps();
    long version =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    UUID request = UUID.randomUUID();
    f.transport().json = response(f, "past_due");
    var unresolved =
        f.service().reconcile(request, f.creation().requestId(), version, f.providerId(), null);
    assertThat(unresolved.requestId()).isEqualTo(request);
    assertThat(unresolved.outcome()).isEqualTo(Outcome.RECONCILING);
    assertThat(unresolved.reason()).isEqualTo("RECOVERY_ORIGIN_UNRESOLVED");
    assertThat(unresolved.committedRowVersion()).isZero();
    var pending =
        one(
            c,
            "SELECT state, failure_reason FROM subscription_lifecycle_operations WHERE request_id = ?",
            request);
    assertThat(pending.get("state", String.class)).isEqualTo("PENDING");
    assertThat(pending.get("failure_reason", String.class)).isEqualTo("RECOVERY_ORIGIN_UNRESOLVED");
    var observation =
        one(
            c,
            "SELECT raw_status, mapping_reason FROM subscription_lifecycle_observations WHERE request_id = ?",
            request);
    assertThat(observation.get("raw_status", String.class)).isEqualTo("past_due");
    assertThat(observation.get("mapping_reason", String.class))
        .isEqualTo("RECOVERY_ORIGIN_UNRESOLVED");
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .isInstanceOf(
            AccountHostingSubscriptionLifecycleService.EntitlementUnavailableException.class);
    assertThat(
            one(
                c,
                "SELECT row_to_json(r)::text AS value, xmin::text AS xmin, past_due_since FROM subscription_lifecycle_receipts r"))
        .isEqualTo(receipt);
    assertThat(
            one(
                c,
                "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_tenant_authority_source_records a"))
        .isEqualTo(authority);
    assertThat(
            c.setup()
                .fetch(
                    "SELECT row_to_json(a)::text AS value, xmin::text AS xmin FROM account_authority_generations a")
                .intoMaps())
        .isEqualTo(generations);
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "account_tenant_entitlement_outbox_events")).isOne();
    assertThat(count(c, "account_authority_outbox_events")).isOne();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
  }

  @Test
  void effectiveCancellationAdvancesMonotonicCutoffWithoutPrematureReservationRelease() {
    Context c = context("1041");
    Fixture f = fixture(c);
    activate(f);
    Instant cancellation =
        Instant.ofEpochSecond(f.clock().instant().plusSeconds(2).getEpochSecond());
    f.transport().json =
        response(f, "active")
            .replace("\"cancel_at\":null", "\"cancel_at\":" + cancellation.getEpochSecond());
    refresh(f);
    f.clock().advance(Duration.between(f.clock().instant(), cancellation));
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    refresh(f);
    var canceled = f.service().readCurrent(f.creation().tenantId());
    assertThat(canceled.subscriptionStatus()).isEqualTo(Status.CANCELED);
    assertThat(canceled.allowPublicJoin()).isFalse();
    assertThat(canceled.gameplayAvailable()).isFalse();
    assertThat(canceled.allowNewGameplayBindings()).isFalse();
    assertThat(canceled.allowNewInstanceStarts()).isFalse();
    assertThat(canceled.cutoffAt()).isEqualTo(cancellation);
    assertThat(canceled.tenantBillingSequence()).isEqualTo(3);
    assertThat(
            new String(
                one(
                        c,
                        "SELECT payload FROM account_tenant_entitlement_outbox_events WHERE tenant_uuid = ? AND tenant_billing_sequence = 3",
                        f.creation().tenantId())
                    .get("payload", byte[].class),
                java.nio.charset.StandardCharsets.UTF_8))
        .contains("TenantBillingStateChanged");
    f.clock().advance(Duration.ofSeconds(30));
    var laterCanceled = f.service().readCurrent(f.creation().tenantId());
    assertThat(laterCanceled.subscriptionStatus()).isEqualTo(Status.CANCELED);
    assertThat(laterCanceled.cutoffAt()).isEqualTo(cancellation);
    assertThat(laterCanceled.gameplayAvailable()).isFalse();
    assertThat(laterCanceled.validUntil()).isEqualTo(f.clock().instant().plusSeconds(15));
    assertThat(laterCanceled.tenantBillingSequence()).isEqualTo(3);
    assertThat(count(c, "subscription_lifecycle_receipts")).isEqualTo(3);
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    // Effective hosting cutoff is not proof that the provider can no longer charge. Neither the
    // typed replacement owner nor structural SQL may strand that still-held original operation.
    assertThatThrownBy(() ->
            in(
                c,
                () ->
                    c.intents()
                        .retainPending(
                            new AccountSubscriptionCreateRequest(
                                UUID.randomUUID(),
                                f.creation().tenantId(),
                                f.creation().owner(),
                                f.creation().planCode(),
                                f.instrument().instrumentUuid(),
                                1,
                                new ProducerEvidence(
                                    f.creation().owner().accountUuid(), UUID.randomUUID(), DIGEST),
                                new AccountSubscriptionCreateRequest.ReplacementFence(
                                    f.creation().subscriptionId(),
                                    canceled.current().rowVersion())))))
        .isInstanceOf(AccountSubscriptionIntentRepository.ConflictException.class);
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription SET superseded_at = clock_timestamp(), "
                        + "superseded_by_request_id = ?, row_version = row_version + 1 WHERE subscription_id = ?",
                    UUID.randomUUID(),
                    f.creation().subscriptionId()));
    assertThat(count(c, "subscription_create_operations")).isOne();
    f.transport().json =
        response(f, "canceled")
            .replace("\"ended_at\":null", "\"ended_at\":" + cancellation.getEpochSecond());
    refresh(f);
    assertThat(f.service().readCurrent(f.creation().tenantId()).tenantBillingSequence())
        .isEqualTo(4);
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNotNull();
    assertThat(c.intents().lookupProviderId(f.providerId()).disposition())
        .isEqualTo(AccountSubscriptionIntentRepository.MappingDisposition.TERMINAL_HISTORY);
    assertThat(
            one(
                    c,
                    "SELECT row_version FROM payment_instrument WHERE instrument_uuid = ?",
                    f.instrument().instrumentUuid())
                .get("row_version", Long.class))
        .isOne();
    var beforeReplacement = c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow();
    in(
        c,
        () ->
            c.intents()
                .retainPending(
                    new AccountSubscriptionCreateRequest(
                        UUID.randomUUID(),
                        f.creation().tenantId(),
                        f.creation().owner(),
                        f.creation().planCode(),
                        f.instrument().instrumentUuid(),
                        1,
                        new ProducerEvidence(
                            f.creation().owner().accountUuid(), UUID.randomUUID(), DIGEST),
                        new AccountSubscriptionCreateRequest.ReplacementFence(
                            f.creation().subscriptionId(), beforeReplacement.rowVersion()))));
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    assertThat(count(c, "subscription_lifecycle_receipts")).isEqualTo(4);
    assertThat(count(c, "subscription_provider_history")).isOne();
  }

  @Test
  void populatedV1029UpgradePreservesIntentQuoteRowAndFlywayHistoryWithoutSynthesizingReceipts() {
    Context c = context("1029");
    Fixture f = fixture(c);
    var before =
        one(
            c,
            "SELECT row_to_json(s)::text AS value, xmin::text AS xmin FROM subscription s WHERE subscription_id = ?",
            f.creation().subscriptionId());
    var intent =
        one(
            c,
            "SELECT row_to_json(o)::text AS value, xmin::text AS xmin FROM subscription_create_operations o WHERE request_id = ?",
            f.creation().requestId());
    var history =
        c.setup().fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank").intoMaps();
    configuration(c).target("1030").load().migrate();
    var after =
        one(
            c,
            "SELECT (to_jsonb(s) - 'lifecycle_inflight_request_id' - 'current_receipt_request_id')::text AS value, xmin::text AS xmin "
                + "FROM subscription s WHERE subscription_id = ?",
            f.creation().subscriptionId());
    // jsonb comparison avoids treating key order as row mutation.
    assertThat(
            one(
                    c,
                    "SELECT ?::jsonb = ?::jsonb AS same",
                    before.get("value", String.class),
                    after.get("value", String.class))
                .get("same", Boolean.class))
        .isTrue();
    assertThat(after.get("xmin", String.class)).isEqualTo(before.get("xmin", String.class));
    assertThat(
            one(
                c,
                "SELECT row_to_json(o)::text AS value, xmin::text AS xmin FROM subscription_create_operations o WHERE request_id = ?",
                f.creation().requestId()))
        .isEqualTo(intent);
    var afterHistory =
        c.setup().fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank").intoMaps();
    assertThat(afterHistory).hasSize(history.size() + 1);
    assertThat(afterHistory.subList(0, history.size())).isEqualTo(history);
    var v1030Subscription =
        one(
            c,
            "SELECT row_to_json(s)::text AS value, xmin::text AS xmin FROM subscription s WHERE subscription_id = ?",
            f.creation().subscriptionId());
    Flyway current = configuration(c).load();
    current.migrate();
    current.validate();
    assertThat(
            one(
                c,
                "SELECT row_to_json(s)::text AS value, xmin::text AS xmin FROM subscription s WHERE subscription_id = ?",
                f.creation().subscriptionId()))
        .isEqualTo(v1030Subscription);
    assertThat(
            one(
                c,
                "SELECT row_to_json(o)::text AS value, xmin::text AS xmin FROM subscription_create_operations o WHERE request_id = ?",
                f.creation().requestId()))
        .isEqualTo(intent);
    var currentHistory =
        c.setup().fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank").intoMaps();
    assertThat(currentHistory.subList(0, afterHistory.size())).isEqualTo(afterHistory);
    assertThat(currentHistory.subList(afterHistory.size(), currentHistory.size()))
        .anySatisfy(row -> {
          assertThat(row.get("version")).isEqualTo("1041");
          assertThat(row.get("script")).isEqualTo("V1041__hosting_first_invoice_completion.sql");
          assertThat(row.get("checksum")).isNotNull();
          assertThat(row.get("success")).isEqualTo(true);
        });
    assertThat(count(c, "subscription_provider_dispatch_claim")).isZero();
    assertThat(count(c, "subscription_provider_history")).isZero();
    assertThat(count(c, "subscription_first_invoices")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
  }

  private static AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch paidClaim(
      Fixture f) {
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            f.context().source(),
            f.context().dsl(),
            f.context().tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            owner(f.context(), f.clock(), f.context().intents(), Duration.ofMinutes(1)),
            custodyRoot);
    var authorized =
        checkout.authorizeAndRetainSuccess(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(checkout.confirmations()).isOne();
    assertThat(count(f.context(), "subscription_first_invoice_completions")).isZero();
    return authorized;
  }

  private static AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim claim(Fixture f) {
    return Objects.requireNonNull(
        f.service().claimProvisioning(f.creation().requestId(), 1, UUID.randomUUID()).claim());
  }

  @Test
  void committedTerminalCancellationReplaysAfterCanceledSubscriptionIsReplaced() {
    FailedResolution f = failedResolution();
    Context c = f.fixture.context();
    var owner = f.fixture.owner();
    var prepared = in(c, () -> owner.prepareTerminalResolution(f.request));
    f.fixture.transport().json = response(f.fixture, "canceled");
    var sdk = f.fixture.observer().observe(prepared.binding());
    var committed =
        in(c, () -> owner.applyTerminalResolution(prepared, sdk, target -> authorized(f)));
    var successor = replaceCanceledSubscription(f.fixture(), f.request());
    List<String> retained = resolutionImage(c);
    var replay = in(c, () -> owner.prepareTerminalResolution(f.request));
    assertThat(replay.replayResult()).isEqualTo(committed);
    assertThat(
            in(
                c,
                () ->
                    owner.applyTerminalResolution(
                        replay,
                        null,
                        target -> {
                          assertThat(target.currentSubscriptionVersion())
                              .isEqualTo(committed.committedRowVersion());
                          return authorized(f);
                        })))
        .isEqualTo(committed);
    assertThat(resolutionImage(c)).isEqualTo(retained);
    assertThat(c.intents().findCurrentByTenant(f.request.tenantId()).orElseThrow().subscriptionId())
        .isEqualTo(successor.subscriptionId());
    assertThatThrownBy(() ->
            in(c, () -> owner.prepareTerminalResolution(withReason(f.request, "changed reason"))))
        .hasMessageContaining("IDEMPOTENCY_CONFLICT");
    assertThat(failedImage(c, f.request.failedRequestId())).isEqualTo(f.failureImage);
  }

  @Test
  void
      terminalCancellationResolutionCommitsOneCanonicalReceiptAndReplaysWithoutChangingFailureHistory() {
    FailedResolution f = failedResolution();
    Context c = f.fixture.context();
    var owner = f.fixture.owner();
    List<String> before = resolutionImage(c);
    var prepared = in(c, () -> owner.prepareTerminalResolution(f.request));
    assertThat(resolutionImage(c)).isEqualTo(before);
    f.fixture.transport().json = response(f.fixture, "canceled");
    var sdk = f.fixture.observer().observe(prepared.binding());
    AtomicInteger callbacks = new AtomicInteger();
    var result =
        in(
            c,
            () ->
                owner.applyTerminalResolution(
                    prepared,
                    sdk,
                    target -> {
                      assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                          .isTrue();
                      assertThat(target.billingOwnerAccountId())
                          .isEqualTo(
                              c.intents()
                                  .findCreation(f.request.creationRequestId())
                                  .orElseThrow()
                                  .owner()
                                  .accountUuid());
                      assertThat(target.currentSubscriptionVersion())
                          .isEqualTo(f.request.expectedSubscriptionVersion());
                      callbacks.incrementAndGet();
                      return authorized(f);
                    }));
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(result.committedRowVersion()).isEqualTo(f.request.expectedSubscriptionVersion() + 2);
    assertThat(count(c, "subscription_lifecycle_terminal_resolutions")).isOne();
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    assertThat(count(c, "account_audit_outbox")).isEqualTo(f.auditRowsBefore + 1);
    assertThat(failedImage(c, f.request.failedRequestId())).isEqualTo(f.failureImage);
    assertThat(f.fixture.service().readCurrent(f.request.tenantId()).subscriptionStatus())
        .isEqualTo(Status.CANCELED);
    List<String> committed = resolutionImage(c);
    var replay = in(c, () -> owner.prepareTerminalResolution(f.request));
    assertThat(replay.replayResult()).isEqualTo(result);
    assertThat(
            in(
                c,
                () ->
                    owner.applyTerminalResolution(
                        replay,
                        null,
                        target -> {
                          callbacks.incrementAndGet();
                          return authorized(f);
                        })))
        .isEqualTo(result);
    assertThat(callbacks).hasValue(2);
    assertThat(resolutionImage(c)).isEqualTo(committed);
    assertThatThrownBy(() ->
            in(c, () -> owner.prepareTerminalResolution(withReason(f.request, "changed reason"))))
        .hasMessageContaining("IDEMPOTENCY_CONFLICT");
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription_lifecycle_operations SET state = 'COMMITTED', row_version = row_version + 1 WHERE request_id = ?",
                    f.request.failedRequestId()));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "DELETE FROM subscription_lifecycle_operator_outbox WHERE request_id = ?",
                    f.request.failedRequestId()));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription_lifecycle_terminal_resolutions SET audit_reason = 'changed' WHERE resolution_request_id = ?",
                    f.request.resolutionRequestId()));
    assertThat(resolutionImage(c)).isEqualTo(committed);
  }

  @Test
  void activeUnresolvedStaleAndWrongBindingResolutionEvidenceNeverInvokesAuthorizationOrWrites() {
    for (String failure : List.of("active", "unresolved", "stale", "wrong-binding")) {
      FailedResolution f = failedResolution();
      Context c = f.fixture.context();
      var prepared = in(c, () -> f.fixture.owner().prepareTerminalResolution(f.request));
      List<String> before = resolutionImage(c);
      f.fixture.transport().json =
          response(f.fixture, failure.equals("active") ? "active" : "canceled");
      if (failure.equals("unresolved")) f.fixture.transport().failure = mock(StripeException.class);
      if (failure.equals("wrong-binding"))
        f.fixture.transport().json =
            f.fixture.transport().json.replace("price_controlled", "price_other");
      var sdk = f.fixture.observer().observe(prepared.binding());
      if (failure.equals("stale")) f.fixture.clock().advance(Duration.ofSeconds(11));
      AtomicInteger callbacks = new AtomicInteger();
      assertThatThrownBy(() ->
              in(
                  c,
                  () ->
                      f.fixture
                          .owner()
                          .applyTerminalResolution(
                              prepared,
                              sdk,
                              target -> {
                                callbacks.incrementAndGet();
                                return authorized(f);
                              })))
          .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
      assertThat(callbacks).hasValue(0);
      assertThat(resolutionImage(c)).isEqualTo(before);
    }
  }

  @Test
  void deniedAuthorizationAndActualDownstreamSqlFailureRetainFailedFenceAndAllOwnerRows() {
    FailedResolution f = failedResolution();
    Context c = f.fixture.context();
    var prepared = in(c, () -> f.fixture.owner().prepareTerminalResolution(f.request));
    f.fixture.transport().json = response(f.fixture, "canceled");
    var sdk = f.fixture.observer().observe(prepared.binding());
    List<String> before = resolutionImage(c);
    assertThatThrownBy(() ->
            in(
                c,
                () ->
                    f.fixture
                        .owner()
                        .applyTerminalResolution(
                            prepared,
                            sdk,
                            target -> {
                              assertThat(count(c, "subscription_lifecycle_terminal_resolutions"))
                                  .isZero();
                              throw new IllegalStateException(
                                  "controlled primary authentication denial");
                            })))
        .hasMessage("controlled primary authentication denial");
    assertThat(resolutionImage(c)).isEqualTo(before);
    c.setup()
        .execute(
            "CREATE FUNCTION reject_resolution_billing() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'controlled resolution billing failure' USING ERRCODE = '23514'; END; $$");
    c.setup()
        .execute(
            "CREATE TRIGGER reject_resolution_billing BEFORE INSERT ON account_tenant_entitlement_outbox_events FOR EACH ROW EXECUTE FUNCTION reject_resolution_billing()");
    assertSqlState(
        "23514",
        () ->
            in(
                c,
                () ->
                    f.fixture
                        .owner()
                        .applyTerminalResolution(prepared, sdk, target -> authorized(f))));
    assertThat(resolutionImage(c)).isEqualTo(before);
    assertThat(failedImage(c, f.request.failedRequestId())).isEqualTo(f.failureImage);
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription SET lifecycle_inflight_request_id = NULL, row_version = row_version + 1 WHERE subscription_id = ?",
                    f.request.subscriptionId()));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "UPDATE subscription SET lifecycle_inflight_request_id = ?, row_version = row_version + 1 WHERE subscription_id = ?",
                    UUID.randomUUID(),
                    f.request.subscriptionId()));
    assertThat(resolutionImage(c)).isEqualTo(before);
  }

  @Test
  void resolutionRequiresExactCapturedVersionsSameOwnerAndMatchingFreshAuthorizationSource() {
    FailedResolution f = failedResolution();
    Context c = f.fixture.context();
    List<String> before = resolutionImage(c);
    for (String changed : List.of("owner", "failed-version", "subscription-version")) {
      Request wrong =
          new Request(
              f.request.resolutionRequestId(),
              f.request.failedRequestId(),
              f.request.creationRequestId(),
              f.request.subscriptionId(),
              f.request.tenantId(),
              f.request.expectedFailedOperationVersion()
                  + (changed.equals("failed-version") ? 1 : 0),
              f.request.expectedSubscriptionVersion()
                  + (changed.equals("subscription-version") ? 1 : 0),
              changed.equals("owner") ? UUID.randomUUID() : f.request.actorAccountId(),
              f.request.controlUiIssuanceOperationId(),
              f.request.controlUiTokenHash(),
              f.request.auditEventId(),
              f.request.auditReason());
      assertThatThrownBy(() -> in(c, () -> f.fixture.owner().prepareTerminalResolution(wrong)))
          .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    }
    var prepared = in(c, () -> f.fixture.owner().prepareTerminalResolution(f.request));
    f.fixture.transport().json = response(f.fixture, "canceled");
    var sdk = f.fixture.observer().observe(prepared.binding());
    assertThatThrownBy(
            () -> in(c, () -> f.fixture.owner().applyTerminalResolution(prepared, sdk, null)))
        .isInstanceOf(NullPointerException.class);
    for (String changed : List.of("actor", "issuance", "hash", "stale-auth")) {
      assertThatThrownBy(() ->
              in(
                  c,
                  () ->
                      f.fixture
                          .owner()
                          .applyTerminalResolution(
                              prepared,
                              sdk,
                              target ->
                                  new AuthorizedActor(
                                      changed.equals("actor")
                                          ? UUID.randomUUID()
                                          : f.request.actorAccountId(),
                                      changed.equals("issuance")
                                          ? UUID.randomUUID()
                                          : f.request.controlUiIssuanceOperationId(),
                                      changed.equals("hash")
                                          ? "b".repeat(64)
                                          : f.request.controlUiTokenHash(),
                                      changed.equals("stale-auth")
                                          ? f.fixture.clock().instant().minusSeconds(1)
                                          : f.fixture.clock().instant()))))
          .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    }
    assertThat(resolutionImage(c)).isEqualTo(before);
  }

  @Test
  void competingResolutionRequestsCommitExactlyOneAndRejectStaleCapturedTarget() throws Exception {
    FailedResolution f = failedResolution();
    Context c = f.fixture.context();
    Request other =
        new Request(
            UUID.randomUUID(),
            f.request.failedRequestId(),
            f.request.creationRequestId(),
            f.request.subscriptionId(),
            f.request.tenantId(),
            f.request.expectedFailedOperationVersion(),
            f.request.expectedSubscriptionVersion(),
            f.request.actorAccountId(),
            f.request.controlUiIssuanceOperationId(),
            f.request.controlUiTokenHash(),
            UUID.randomUUID(),
            "second controlled resolution");
    var first = in(c, () -> f.fixture.owner().prepareTerminalResolution(f.request));
    var second = in(c, () -> f.fixture.owner().prepareTerminalResolution(other));
    f.fixture.transport().json = response(f.fixture, "canceled");
    var firstSdk = f.fixture.observer().observe(first.binding());
    var secondSdk = f.fixture.observer().observe(second.binding());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var a =
          executor.submit(() -> {
            ready.countDown();
            await(go);
            return attemptResolution(f, first, firstSdk);
          });
      var b =
          executor.submit(() -> {
            ready.countDown();
            await(go);
            return attemptResolution(f, second, secondSdk);
          });
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      go.countDown();
      assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true, false);
    } finally {
      go.countDown();
      executor.shutdownNow();
    }
    assertThat(count(c, "subscription_lifecycle_terminal_resolutions")).isOne();
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(failedImage(c, f.request.failedRequestId())).isEqualTo(f.failureImage);
  }

  private static boolean attemptResolution(
      FailedResolution f,
      AccountHostingSubscriptionLifecycleRepository.ResolutionPreparation prepared,
      StripeHostingSubscriptionObserver.Result sdk) {
    try {
      in(
          f.fixture.context(),
          () ->
              f.fixture
                  .owner()
                  .applyTerminalResolution(
                      prepared,
                      sdk,
                      target ->
                          new AuthorizedActor(
                              prepared.request().actorAccountId(),
                              prepared.request().controlUiIssuanceOperationId(),
                              prepared.request().controlUiTokenHash(),
                              f.fixture.clock().instant())));
      return true;
    } catch (AccountSubscriptionIntentRepository.FenceRejectedException lostRace) {
      return false;
    }
  }

  private static FailedResolution failedResolution() {
    Context c = context("1041");
    Fixture f = fixture(c);
    var claim = committedProviderDispatch(f).claim();
    UUID failed = UUID.randomUUID();
    f.transport().json = response(f, "active").replace("price_controlled", "price_wrong");
    for (int attempt = 1; attempt <= 3; attempt++) {
      assertThat(
              f.service()
                  .reconcile(
                      failed,
                      f.creation().requestId(),
                      claim.subscriptionRowVersion(),
                      f.providerId(),
                      claim.attemptId())
                  .outcome())
          .isEqualTo(attempt == 3 ? Outcome.TERMINAL_FAILURE : Outcome.RECONCILING);
      f.clock().advance(Duration.ofSeconds(2));
    }
    long version =
        one(
                c,
                "SELECT row_version FROM subscription_lifecycle_operations WHERE request_id = ?",
                failed)
            .get(0, Long.class);
    long current =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    Request request =
        new Request(
            UUID.randomUUID(),
            failed,
            f.creation().requestId(),
            f.creation().subscriptionId(),
            f.creation().tenantId(),
            version,
            current,
            f.creation().owner().accountUuid(),
            UUID.randomUUID(),
            "a".repeat(64),
            UUID.randomUUID(),
            "Controlled canceled provider recovery");
    return new FailedResolution(
        f, request, failedImage(c, failed), count(c, "account_audit_outbox"));
  }

  private static AccountSubscriptionCreationRecord replaceCanceledSubscription(
      Fixture f, Request request) {
    Context c = f.context();
    var predecessor = c.intents().findCurrentByTenant(request.tenantId()).orElseThrow();
    return in(
        c,
        () ->
            c.intents()
                .retainPending(
                    new AccountSubscriptionCreateRequest(
                        UUID.randomUUID(),
                        request.tenantId(),
                        f.creation().owner(),
                        f.creation().planCode(),
                        f.instrument().instrumentUuid(),
                        1,
                        new ProducerEvidence(request.actorAccountId(), UUID.randomUUID(), DIGEST),
                        new AccountSubscriptionCreateRequest.ReplacementFence(
                            request.subscriptionId(), predecessor.rowVersion()))));
  }

  private static AuthorizedActor authorized(FailedResolution f) {
    return new AuthorizedActor(
        f.request.actorAccountId(),
        f.request.controlUiIssuanceOperationId(),
        f.request.controlUiTokenHash(),
        f.fixture.clock().instant());
  }

  private static Request withReason(Request original, String reason) {
    return new Request(
        original.resolutionRequestId(),
        original.failedRequestId(),
        original.creationRequestId(),
        original.subscriptionId(),
        original.tenantId(),
        original.expectedFailedOperationVersion(),
        original.expectedSubscriptionVersion(),
        original.actorAccountId(),
        original.controlUiIssuanceOperationId(),
        original.controlUiTokenHash(),
        original.auditEventId(),
        reason);
  }

  private static String failedImage(Context c, UUID failed) {
    return one(
            c,
            "SELECT to_jsonb(operation)::text || to_jsonb(notice)::text FROM subscription_lifecycle_operations operation JOIN subscription_lifecycle_operator_outbox notice USING (request_id) WHERE request_id = ?",
            failed)
        .get(0, String.class);
  }

  private static List<String> resolutionImage(Context c) {
    List<String> image = new ArrayList<>();
    for (String table :
        List.of(
            "subscription",
            "subscription_current_observations",
            "subscription_lifecycle_operations",
            "subscription_lifecycle_attempts",
            "subscription_lifecycle_observations",
            "subscription_lifecycle_receipts",
            "subscription_lifecycle_terminal_resolutions",
            "subscription_lifecycle_operator_outbox",
            "subscription_provider_history",
            "subscription_provider_terminal_resolutions",
            "subscription_instrument_reservations",
            "account_audit_outbox",
            "account_tenant_entitlement_outbox_events",
            "account_tenant_authority_source_records",
            "account_authority_generations")) {
      image.add(
          one(
                  c,
                  "SELECT coalesce(jsonb_agg(to_jsonb(value) ORDER BY to_jsonb(value)::text)::text, '[]') FROM "
                      + table
                      + " value")
              .get(0, String.class));
    }
    return List.copyOf(image);
  }

  private static List<String> firstInvoiceImage(Context c) {
    List<String> image = new ArrayList<>(resolutionImage(c));
    for (String table :
        List.of(
            "subscription_provisioning_work",
            "subscription_provisioning_attempts",
            "subscription_first_invoices",
            "subscription_first_invoice_confirmations",
            "subscription_first_invoice_dispatches",
            "subscription_first_invoice_authorizations",
            "subscription_first_invoice_command_claims",
            "subscription_first_invoice_success_evidence",
            "subscription_first_invoice_completions",
            "account_tenant_entitlement_outbox_streams",
            "account_authority_outbox_streams",
            "account_authority_outbox_events")) {
      image.add(
          one(
                  c,
                  "SELECT coalesce(jsonb_agg(to_jsonb(value) ORDER BY to_jsonb(value)::text)::text, '[]') FROM "
                      + table
                      + " value")
              .get(0, String.class));
    }
    return List.copyOf(image);
  }

  /** Controlled authorization callback only; no genuine actor/primary-authentication claim. */
  private record FailedResolution(
      Fixture fixture, Request request, String failureImage, long auditRowsBefore) {}

  private static void activate(Fixture f) {
    var payment = paidClaim(f);
    assertThat(
            f.service()
                .reconcile(
                    payment.lifecycleRequestId(),
                    f.creation().requestId(),
                    payment.expectedRowVersion(),
                    f.providerId(),
                    null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
  }

  private static AccountHostingSubscriptionLifecycleRepository.ProviderDispatch
      committedProviderDispatch(Fixture f) {
    var lifecycle = owner(f.context(), f.clock(), f.context().intents(), Duration.ofMinutes(1));
    var claim =
        Objects.requireNonNull(
            in(f.context(), () -> lifecycle.claim(f.creation().requestId(), 1, UUID.randomUUID()))
                .claim());
    var prepared =
        in(f.context(), () -> lifecycle.prepareProviderDispatch(claim, UUID.randomUUID()));
    var dispatch = in(f.context(), () -> lifecycle.readProviderDispatch(prepared));
    assertThat(dispatch.initialCallAllowed()).isTrue();
    return dispatch;
  }

  private static TransitionResult commitInitialProviderCancellation(Fixture f) {
    var dispatch = committedProviderDispatch(f);
    f.transport().json = response(f, "canceled");
    var result =
        f.service()
            .reconcile(
                UUID.randomUUID(),
                f.creation().requestId(),
                dispatch.claim().subscriptionRowVersion(),
                f.providerId(),
                dispatch.claim().attemptId());
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    int reads = f.transport().reads;
    var replay =
        in(
            f.context(),
            () -> f.owner().resumeProvisioningCancellation(dispatch.claim(), result.requestId()));
    assertThat(replay.result()).isEqualTo(result);
    assertThat(f.transport().reads).isEqualTo(reads);
    return result;
  }

  private static void refresh(Fixture f) {
    long version =
        f.context()
            .intents()
            .findCurrentByTenant(f.creation().tenantId())
            .orElseThrow()
            .rowVersion();
    assertThat(
            f.service()
                .reconcile(
                    UUID.randomUUID(), f.creation().requestId(), version, f.providerId(), null)
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
  }

  private static Fixture fixture(Context c) {
    long row = ROWS.incrementAndGet();
    UUID account =
        CanonicalHostingSubscriptionTestFixture.createBillingAccount(c.dsl(), c.tx())
            .getAccountUuid();
    UUID tenant = UUID.randomUUID();
    UUID createRequest = UUID.randomUUID();
    UUID createOperation = UUID.randomUUID();
    String key = "game-" + row;
    String requestDigest =
        GameTenantCreationDigest.requestDigest(
            "prod", createRequest, key, "Controlled hosting", "Storage only");
    var source =
        new FreshTenantCreationEvidence(
            1,
            "prod",
            createRequest,
            createOperation,
            requestDigest,
            tenant,
            row,
            key,
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "prod",
                createRequest,
                createOperation,
                requestDigest,
                tenant,
                row,
                key,
                "NEW_GAME_ROW"));
    in(
        c,
        () -> {
          new FreshTenantIdentityAssociationRepository(c.dsl(), "prod").importVerified(source);
          return new AccountAuthorityGenerationRepository(c.dsl()).initializeTenantIfAbsent(tenant);
        });
    UUID authorization = UUID.randomUUID();
    var creator =
        new FreshTenantCreatorEvidence(
            1,
            source,
            account,
            authorization,
            DIGEST,
            FreshTenantCreatorDigest.evidenceDigest(1, source, account, authorization, DIGEST));
    var owner =
        in(
            c,
            () ->
                new AccountInitialTenantBillingOwnerRepository(c.dsl())
                    .establishInitial(
                        new AccountInitialTenantBillingOwnerRepository.InitialRequest(
                            UUID.randomUUID(), creator, UUID.randomUUID(), 1, true)));
    var customers = new AccountBillingCustomerRepository(c.dsl());
    var pendingCustomer =
        in(c, () -> customers.retainIntent(account, UUID.randomUUID(), UUID.randomUUID()))
            .customer();
    var customer =
        in(
            c,
            () ->
                customers.recordObservation(
                    account,
                    pendingCustomer.customerProvisioningRequestId(),
                    1,
                    UUID.randomUUID(),
                    AccountBillingCustomerRecord.Observation.CONFIRMED,
                    "cus_" + row,
                    DIGEST));
    var instrument =
        in(
            c,
            () ->
                new AccountPaymentInstrumentRepository(c.dsl())
                    .retainAttachment(
                        new AccountPaymentInstrumentRepository.Attachment(
                            UUID.randomUUID(),
                            UUID.randomUUID(),
                            account,
                            customer.customerProvisioningRequestId(),
                            customer.providerCustomerId(),
                            "pm_" + row,
                            AccountPaymentInstrumentRecord.State.ATTACHABLE,
                            new AccountPaymentInstrumentRecord.DisplayMetadata(
                                "visa", "4242", 12, 2030),
                            DIGEST)));
    var creation =
        in(
            c,
            () ->
                c.intents()
                    .retainPending(
                        new AccountSubscriptionCreateRequest(
                            UUID.randomUUID(),
                            tenant,
                            new OwnerFence(account, owner.ownerVersion(), owner.ownerGeneration()),
                            "hosting",
                            instrument.instrumentUuid(),
                            1,
                            new ProducerEvidence(account, UUID.randomUUID(), DIGEST),
                            null)));
    var clock = new MutableClock(creation.createdAt().plusSeconds(1));
    var transport = new ControlledTransport();
    var repository = owner(c, clock, c.intents());
    var observer =
        new StripeHostingSubscriptionObserver(
            new com.stripe.StripeClient(transport),
            clock,
            Duration.ofMillis(250),
            Duration.ofSeconds(1));
    var service =
        new AccountHostingSubscriptionLifecycleService(
            repository, observer, new DataSourceTransactionManager(c.source()));
    Fixture fixture =
        new Fixture(
            c, creation, instrument, "sub_" + row, clock, transport, repository, observer, service);
    transport.json = response(fixture, "active");
    return fixture;
  }

  private static AccountHostingSubscriptionLifecycleRepository owner(
      Context c, Clock clock, AccountSubscriptionIntentRepository intents) {
    return owner(c, clock, intents, Duration.ofSeconds(10));
  }

  private static AccountHostingSubscriptionLifecycleRepository owner(
      Context c, Clock clock, AccountSubscriptionIntentRepository intents, Duration claimLease) {
    return new AccountHostingSubscriptionLifecycleRepository(
        c.dsl(),
        intents,
        clock,
        new ReconciliationLimits(4, 3, claimLease, Duration.ofSeconds(1), Duration.ofHours(1)),
        new AccountHostingSubscriptionLifecyclePolicy(
            Duration.ofSeconds(15),
            new RecoveryTiming(Duration.ofSeconds(60), Duration.ofSeconds(120))),
        "prod",
        false);
  }

  private static AccountHostingSubscriptionLifecycleService service(
      Context c,
      AccountHostingSubscriptionLifecycleRepository owner,
      ControlledTransport transport,
      Clock clock) {
    return new AccountHostingSubscriptionLifecycleService(
        owner,
        new StripeHostingSubscriptionObserver(
            new com.stripe.StripeClient(transport),
            clock,
            Duration.ofMillis(250),
            Duration.ofSeconds(1)),
        new DataSourceTransactionManager(c.source()));
  }

  @SuppressFBWarnings(
      value = "VA_FORMAT_STRING_USES_NEWLINE",
      justification =
          "This is a JSON test fixture whose text block intentionally retains LF characters independent of the host console line separator.")
  private static String response(Fixture f, String status) {
    return """
    {"id":"%s","object":"subscription","customer":"%s","default_payment_method":"%s",
     "livemode":false,"status":"%s","cancel_at_period_end":false,"cancel_at":null,"canceled_at":null,"ended_at":null,
     "metadata":{"firemud_metadata_schema_version":"1","firemud_operation_type":"subscription_provisioning",
      "firemud_operation_id":"%s","firemud_subscription_id":"%s"},
     "items":{"object":"list","data":[{"id":"si_controlled","object":"subscription_item","subscription":"%s",
      "quantity":1,"current_period_start":%d,"current_period_end":%d,"price":{"id":"%s","object":"price"}}],"has_more":false}}
    """
        .formatted(
            f.providerId(),
            f.creation().providerCustomerId(),
            f.instrument().providerPaymentMethodId(),
            status,
            f.creation().subscriptionProvisioningRequestId(),
            f.creation().subscriptionId(),
            f.providerId(),
            f.creation().createdAt().getEpochSecond(),
            f.creation().createdAt().getEpochSecond() + 3600,
            f.creation().planQuote().providerPriceId());
  }

  private static Context context(String target) {
    String schema = "hosting_lifecycle_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    source.setSchema(schema);
    var setup = DSL.using(source, SQLDialect.POSTGRES);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    var catalog =
        new AccountHostingPlanCatalog(
            List.of(
                new AccountHostingPlanCatalog.ConfiguredPlan(
                    "hosting", "price_controlled", "1", "100", "2", "1048576")));
    var c =
        new Context(
            source, schema, setup, dsl, tx, new AccountSubscriptionIntentRepository(dsl, catalog));
    configuration(c).target(target).load().migrate();
    return c;
  }

  private static FluentConfiguration configuration(Context c) {
    return Flyway.configure()
        .dataSource(c.source())
        .schemas(c.schema())
        .defaultSchema(c.schema())
        .placeholders(Map.of("serviceSchema", c.schema()))
        .locations("classpath:db/migration", "classpath:db/migration/saga");
  }

  private static <T> T in(Context c, Supplier<T> body) {
    return Objects.requireNonNull(c.tx().execute(s -> body.get()));
  }

  private static org.jooq.Record one(Context c, String sql, Object... bindings) {
    return Objects.requireNonNull(c.setup().fetchOne(sql, bindings));
  }

  private static long count(Context c, String table) {
    return one(c, "SELECT count(*) FROM " + table).get(0, Long.class);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Controlled SDK read barrier timed out");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Controlled SDK read interrupted", interrupted);
    }
  }

  private static void assertSqlState(String state, Runnable body) {
    assertSqlState(state, null, body);
  }

  private static void assertSqlState(String state, String diagnostic, Runnable body) {
    assertSqlState(state, diagnostic, null, body);
  }

  private static void assertSqlState(
      String state, String diagnostic, String constraint, Runnable body) {
    assertThatThrownBy(body::run)
        .satisfies(failure -> {
          for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
              assertThat(sql.getSQLState()).isEqualTo(state);
              if (diagnostic != null) {
                assertThat(sql.getMessage()).contains(diagnostic);
              }
              if (constraint != null) {
                assertThat((Throwable) sql)
                    .isInstanceOfSatisfying(
                        org.postgresql.util.PSQLException.class,
                        postgres ->
                            assertThat(postgres.getServerErrorMessage().getConstraint())
                                .isEqualTo(constraint));
              }
              return;
            }
          }
          throw new AssertionError("Expected actual PostgreSQL constraint refusal", failure);
        });
  }

  private record Context(
      DriverManagerDataSource source,
      String schema,
      DSLContext setup,
      DSLContext dsl,
      TransactionTemplate tx,
      AccountSubscriptionIntentRepository intents) {}

  private record Fixture(
      Context context,
      AccountSubscriptionCreationRecord creation,
      AccountPaymentInstrumentRecord instrument,
      String providerId,
      MutableClock clock,
      ControlledTransport transport,
      AccountHostingSubscriptionLifecycleRepository owner,
      StripeHostingSubscriptionObserver observer,
      AccountHostingSubscriptionLifecycleService service) {}

  private static final class ControlledTransport implements StripeResponseGetter {
    private String json;
    private StripeException failure;
    private Runnable duringRead;
    private int reads;

    @Override
    @SuppressWarnings("unchecked")
    public <T extends StripeObject> T request(
        BaseAddress address,
        RequestMethod method,
        String path,
        Map<String, Object> params,
        Type type,
        RequestOptions options,
        ApiMode mode)
        throws StripeException {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      assertThat(method).isEqualTo(RequestMethod.GET);
      assertThat(path).startsWith("/v1/subscriptions/");
      reads++;
      Runnable action = duringRead;
      duringRead = null;
      if (action != null) {
        action.run();
      }
      if (failure != null) {
        throw failure;
      }
      return (T) com.stripe.net.ApiResource.GSON.fromJson(json, type);
    }

    @Override
    public InputStream requestStream(
        BaseAddress address,
        RequestMethod method,
        String path,
        Map<String, Object> params,
        RequestOptions options,
        ApiMode mode)
        throws StripeException {
      throw new AssertionError("No streaming or provider mutations are allowed");
    }
  }
}
