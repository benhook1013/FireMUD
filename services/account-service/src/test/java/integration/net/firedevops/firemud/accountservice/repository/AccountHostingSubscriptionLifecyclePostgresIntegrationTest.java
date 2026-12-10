package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
import integration.net.firedevops.firemud.accountservice.repository.CanonicalHostingSubscriptionTestFixture.ControlledFirstInvoiceTransport;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.client.StripeVerifiedPaymentIntent;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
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
  @TempDir Path invoiceCheckoutDirectory;

  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final AtomicLong ROWS = new AtomicLong(10_000);

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void originalProvisioningClaimWaitsDuringSignedLifecyclePreparation() {
    Context c = context("latest");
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
    Context c = context("latest");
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
                    "SELECT completion.committed_transaction_id = receipt.committed_transaction_id AND audit.xmin::text::bigint = (completion.committed_transaction_id & 4294967295::bigint) AS same_transaction "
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
    Context c = context("latest");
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
      Context c = context("latest");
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
      // The deferred receipt guard checks completion existence, receipt digest and transaction.
      // A tuple-only mismatch passes that guard and reaches the exact provisioning predicate.
      String expectedDiagnostic =
          fault.equals("tuple")
              ? "Provisioning confirmation lacks its exact lifecycle receipt"
              : "First authorizing hosting receipt requires same-transaction checkout completion";
      String expectedConstraint =
          fault.equals("tuple") ? null : "first_invoice_receipt_completion_consistency";
      assertSqlState(
          "23514",
          expectedDiagnostic,
          expectedConstraint,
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
    Context c = context("latest");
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
      Context c = context("latest");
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var delivery = checkout.unconfirmedSignedSuccess();
    var verified = checkout.verifier().verify(delivery.payload(), delivery.signature());
    var payments = mock(AccountHostingFirstInvoicePaymentRepository.class);
    var provider = mock(StripeHostingFirstInvoicePaymentClient.class);
    var lifecycle = mock(AccountHostingSubscriptionLifecycleService.class);
    when(payments.classifySignedEvent(any()))
        .thenAnswer(invocation -> {
          VerifiedEvent candidate = invocation.getArgument(0);
          assertThat(candidate.providerEventId()).isEqualTo(verified.providerEventId());
          var committedIntake =
              c.setup()
                  .fetchSingle(
                      "SELECT raw_payload, verified_payment_intent::text AS payment, payload_sha256, processing_status "
                          + "FROM stripe_event_inbox WHERE provider_event_id = ?",
                      verified.providerEventId());
          assertThat(committedIntake.get("raw_payload", byte[].class)).isNull();
          assertThat(
                  StripeVerifiedPaymentIntent.fromJson(
                      committedIntake.get("payment", String.class)))
              .isEqualTo(verified.successfulPaymentIntent());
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
            "SELECT raw_payload, verified_payment_intent::text AS payment, payload_sha256, processing_status "
                + "FROM stripe_event_inbox WHERE provider_event_id = ?",
            verified.providerEventId());
    assertThat(retained.get("raw_payload", byte[].class)).isNull();
    assertThat(StripeVerifiedPaymentIntent.fromJson(retained.get("payment", String.class)))
        .isEqualTo(verified.successfulPaymentIntent());
    assertThat(retained.get("payload_sha256", String.class)).isEqualTo(verified.payloadSha256());
    assertThat(retained.get("processing_status", String.class)).isEqualTo("PENDING");
    assertThatThrownBy(() ->
            in(
                c,
                () ->
                    c.dsl()
                        .execute(
                            """
                            INSERT INTO stripe_event_inbox (
                                provider_event_id, verified_payment_intent, payload_sha256, event_type,
                                provider_created_at_epoch_seconds, provider_api_version, livemode,
                                received_at, processing_status)
                            SELECT provider_event_id || '_duplicate', ?::json, payload_sha256, event_type,
                                provider_created_at_epoch_seconds, provider_api_version, livemode,
                                received_at, processing_status
                            FROM stripe_event_inbox WHERE provider_event_id = ?
                            """,
                            "{\"amount\":\"invalid\",\"amount\":1200}",
                            verified.providerEventId())))
        .hasMessageContaining("stripe_event_inbox_projected_payment_fields");
    var differingDelivery =
        checkout.signWebhookPayload(
            delivery
                .payload()
                .replaceFirst("\"amount_received\"\\s*:\\s*\\d+", "\"amount_received\":1"));
    var different =
        checkout.verifier().verify(differingDelivery.payload(), differingDelivery.signature());
    assertThat(different.providerEventId()).isEqualTo(verified.providerEventId());
    assertThat(different.successfulPaymentIntent())
        .isNotEqualTo(verified.successfulPaymentIntent());
    assertThatThrownBy(
            () -> owner.completeSigned(differingDelivery.payload(), differingDelivery.signature()))
        .isInstanceOf(StripeEventInboxConflictException.class);
    verify(payments).classifySignedEvent(any());
    verifyNoInteractions(provider, lifecycle);
  }

  @Test
  void lateSignedSuccessCompletesConsumedAuthorizationWithoutAnotherProviderConfirmation()
      throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            owner(c, f.clock(), c.intents(), Duration.ofMinutes(1)));
    var provisionalSuccess = checkout.unconfirmedSignedSuccess();
    var authorized =
        checkout.prepareConfirmationNearDatabaseExpiry(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    checkout.advanceToLaterProviderSecond(authorized.requestId());
    f.clock().advanceToAtLeast(databaseClock(c));
    assertThat(f.clock().instant()).isBefore(authorized.validUntil());
    assertThat(authorized.validUntil()).isBefore(checkout.invoice().expiresAt());
    assertThat(
            checkout
                .provider()
                .confirm(
                    authorized,
                    () ->
                        in(
                            c,
                            () ->
                                checkout
                                    .payments()
                                    .claimCommand(
                                        authorized,
                                        checkout.invoice().ownerAccountId(),
                                        checkout.provider().confirmationTransportBudget(),
                                        authorized.validUntil().plusSeconds(60))),
                    claim -> checkout.authorizeProviderDispatch(authorized, claim))
                .status())
        .isEqualTo("succeeded");
    assertThat(databaseClock(c)).isBefore(authorized.validUntil());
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
    c.tx()
        .executeWithoutResult(ignored -> {
          c.dsl().execute("SET LOCAL statement_timeout = '30s'");
          c.dsl()
              .fetchOne(
                  "SELECT pg_sleep_until(?::timestamptz)",
                  authorized.validUntil().plusSeconds(1).atOffset(ZoneOffset.UTC));
        });
    var afterConsentExpiry = databaseClock(c);
    assertThat(afterConsentExpiry).isAfter(authorized.validUntil());
    f.clock().advanceToAtLeast(afterConsentExpiry);
    assertThat(f.clock().instant()).isAfter(authorized.validUntil());
    Clock observationClock = Clock.systemUTC();
    assertThat(observationClock.instant()).isAfter(authorized.validUntil());
    var redeliveredSuccessEvent = checkout.signedSuccess(observationClock);
    assertThat(redeliveredSuccessEvent.payload())
        .isEqualTo(successEventAtProviderSuccess.payload());
    assertThat(redeliveredSuccessEvent.signature())
        .isNotEqualTo(successEventAtProviderSuccess.signature());
    var owner =
        new net.firedevops.firemud.accountservice.service.session
            .AccountHostingFirstInvoicePaymentService(
            mock(
                net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                    .class),
            mock(
                net.firedevops.firemud.accountservice.service.session
                    .AccountRecentReauthenticationService.class),
            new AccountHostingFirstInvoicePaymentRepository(c.dsl(), c.intents(), observationClock),
            new StripeEventInboxRepository(c.dsl()),
            checkout.providerForReadback(observationClock),
            checkout.verifierForReadback(observationClock),
            f.service(),
            new DataSourceTransactionManager(c.source()));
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
    assertThat(checkout.lastConfirmationIdempotencyKey())
        .isEqualTo(authorized.providerIdempotencyId().toString());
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
    int invoiceReadsBeforeReplay = checkout.providerReads();
    assertThat(
            owner.completeSigned(
                redeliveredSuccessEvent.payload(), redeliveredSuccessEvent.signature()))
        .isEqualTo(completion);
    assertThat(f.transport().reads).isEqualTo(subscriptionReadsBeforeReplay);
    assertThat(checkout.providerReads()).isEqualTo(invoiceReadsBeforeReplay);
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
  void retainSignedSuccessRequiresProviderPayloadBeforeInboxWrite() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);

    assertThatThrownBy(checkout::retainSignedSuccess)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("A retained provider-success payload is required for signed success");
    assertThat(count(c, "stripe_event_inbox")).isZero();

    var synthetic = checkout.syntheticSignedSuccess();
    assertThat(
            checkout
                .verifier()
                .verify(synthetic.payload(), synthetic.signature())
                .providerEventId())
        .isNotBlank();
    assertThat(count(c, "stripe_event_inbox")).isZero();
  }

  @Test
  void exactPaidInvoiceAfterConsentCompletesWithoutLocalCommandClaimOrProviderPost()
      throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var consent =
        one(
                c,
                "SELECT consented_at FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                dispatch.requestId())
            .get(0, OffsetDateTime.class)
            .toInstant();

    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(checkout.confirmations()).isZero();
    checkout.advanceToLaterProviderSecond(dispatch.requestId());
    checkout.status("succeeded");
    var signed = checkout.syntheticSignedSuccess();
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    assertThat(Instant.ofEpochSecond(verified.eventCreatedAtEpochSeconds())).isAfter(consent);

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
    var completion = owner.completeSigned(signed.payload(), signed.signature());

    assertThat(completion.state()).isEqualTo("COMMITTED");
    assertThat(completion.requestId()).isEqualTo(dispatch.requestId());
    assertThat(checkout.confirmations()).isZero();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
    assertThat(count(c, "subscription_first_invoice_completions")).isOne();
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(f.service().readCurrent(f.creation().tenantId()).receiptRequestId())
        .isEqualTo(dispatch.lifecycleRequestId());
    assertThat(
            in(
                c,
                () ->
                    checkout
                        .payments()
                        .completed(f.creation().subscriptionId(), dispatch.lifecycleRequestId())))
        .isTrue();
  }

  @Test
  void firstInvoiceConsentUsesDatabaseTimeAndReservesConfiguredSkew() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    f.clock().advance(Duration.ofSeconds(30));
    var beforeConsent = new AtomicReference<Instant>();
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD,
            () -> {
              f.clock().advance(Duration.ofSeconds(-30));
              beforeConsent.set(
                  c.dsl()
                      .fetchSingle("SELECT clock_timestamp()")
                      .get(0, OffsetDateTime.class)
                      .toInstant());
            });
    var afterConsent =
        c.dsl().fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
    var retained =
        one(
            c,
            "SELECT consent.consented_at, auth.consented_at, auth.valid_until, "
                + "proof.issued_at FROM subscription_first_invoice_confirmations consent "
                + "JOIN subscription_first_invoice_authorizations auth USING (request_id) "
                + "JOIN account_recent_reauthentication_evidence proof "
                + "ON proof.evidence_id = auth.reauthentication_evidence_id "
                + "WHERE consent.request_id = ?",
            dispatch.requestId());
    var consentedAt = retained.get(0, OffsetDateTime.class).toInstant();
    var issuedAt = retained.get(3, OffsetDateTime.class).toInstant();
    assertThat(consentedAt).isBetween(beforeConsent.get(), afterConsent).isAfterOrEqualTo(issuedAt);
    assertThat(retained.get(1, OffsetDateTime.class).toInstant()).isEqualTo(consentedAt);
    assertThat(retained.get(2, OffsetDateTime.class).toInstant())
        .isEqualTo(issuedAt.plusSeconds(270));
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void expiredConsentSuppressesProviderReadsAndDoesNotClaimAnAvailableCommand() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    Instant databaseNow =
        one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
    Duration authorizationWindow =
        Duration.ofMillis(Duration.between(databaseNow, dispatch.validUntil()).toMillis() + 1_000);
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);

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
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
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
  void incompleteInitialCheckoutRollsBackAndNormalWriterCommits(boolean includeDispatch) {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    UUID subscriptionId = checkout.invoice().subscriptionId();
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD,
            () -> {
              long previousConsumptions = count(c, "account_recent_reauthentication_consumptions");
              // Each statement succeeds. The incomplete journal is refused at transaction commit.
              assertSqlState(
                  "23514",
                  "First-invoice consent requires its initial dispatch and authorization at commit",
                  () ->
                      in(
                          c,
                          () -> {
                            assertThat(
                                    c.dsl()
                                        .execute(
                                            """
                                            INSERT INTO account_recent_reauthentication_consumptions
                                                (evidence_id, request_id, account_uuid, purpose,
                                                 creation_operation_id, consumed_at)
                                            SELECT proof.evidence_id, proof.request_id, proof.account_uuid,
                                                proof.purpose, proof.creation_operation_id, proof.issued_at
                                            FROM subscription_first_invoice_operation_fences fence
                                            JOIN account_recent_reauthentication_evidence proof
                                                ON proof.evidence_id = fence.reauthentication_evidence_id
                                            WHERE fence.subscription_id = ?
                                            """,
                                            subscriptionId))
                                .isOne();
                            assertThat(
                                    c.dsl()
                                        .execute(
                                            """
                                            INSERT INTO subscription_first_invoice_confirmations
                                                (request_id, subscription_id, account_uuid, tuple_digest,
                                                 expected_row_version, reauthentication_evidence_id,
                                                 provider_idempotency_id, lifecycle_request_id, audit_event_id,
                                                 consented_at, valid_until)
                                            SELECT fence.request_id, fence.subscription_id, fence.account_uuid,
                                                fence.tuple_digest, fence.expected_row_version, proof.evidence_id,
                                                ?, ?, ?, proof.issued_at,
                                                LEAST(fence.invoice_expires_at, proof.issued_at
                                                    + (proof.recent_age_seconds - proof.max_clock_skew_seconds)
                                                    * INTERVAL '1 second')
                                            FROM subscription_first_invoice_operation_fences fence
                                            JOIN account_recent_reauthentication_evidence proof
                                                ON proof.evidence_id = fence.reauthentication_evidence_id
                                            WHERE fence.subscription_id = ?
                                            """,
                                            UUID.randomUUID(),
                                            UUID.randomUUID(),
                                            UUID.randomUUID(),
                                            subscriptionId))
                                .isOne();
                            if (includeDispatch) {
                              assertThat(
                                      c.dsl()
                                          .execute(
                                              """
                                              INSERT INTO subscription_first_invoice_dispatches
                                                  (request_id, subscription_id, authorized_at)
                                              SELECT request_id, subscription_id, consented_at
                                              FROM subscription_first_invoice_confirmations
                                              WHERE subscription_id = ?
                                              """,
                                              subscriptionId))
                                  .isOne();
                            }
                            return true;
                          }));
              assertThat(count(c, "account_recent_reauthentication_consumptions"))
                  .isEqualTo(previousConsumptions);
              assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
              assertThat(count(c, "subscription_first_invoice_dispatches")).isZero();
              assertThat(count(c, "subscription_first_invoice_authorizations")).isZero();
            });
    assertThat(
            one(
                    c,
                    """
                    SELECT auth.authorization_version
                    FROM subscription_first_invoice_confirmations consent
                    JOIN subscription_first_invoice_dispatches dispatch
                        USING (request_id, subscription_id, created_transaction_id)
                    JOIN subscription_first_invoice_authorizations auth
                        USING (request_id, subscription_id, created_transaction_id)
                    WHERE consent.request_id = ? AND consent.subscription_id = ?
                        AND auth.reauthentication_evidence_id = consent.reauthentication_evidence_id
                    """,
                    dispatch.requestId(),
                    subscriptionId)
                .get(0, Long.class))
        .isEqualTo(1L);
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void signedSuccessJournalRejectsEventsBeforeTheOriginalConsentSecond() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var consent =
        one(
                c,
                "SELECT consented_at FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                dispatch.requestId())
            .get(0, OffsetDateTime.class);
    var signed = checkout.signedSuccess();
    var verifiedSuccess = checkout.verifier().verify(signed.payload(), signed.signature());
    // The controlled positive payment is in a later provider second.
    assertThat(verifiedSuccess.eventCreatedAtEpochSeconds()).isGreaterThan(consent.toEpochSecond());
    var earlier =
        checkout.signWebhookPayload(
            signed
                .payload()
                .replace("evt_", "evt_before_consent_")
                .replace(
                    "\"created\":" + verifiedSuccess.eventCreatedAtEpochSeconds() + ",",
                    "\"created\":" + (consent.toEpochSecond() - 1) + ","));
    var verified = checkout.verifier().verify(earlier.payload(), earlier.signature());
    in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(verified));
    assertThat(
            one(
                    c,
                    "SELECT account_first_invoice_signed_success_retained(?, false)",
                    checkout.invoice().paymentIntentId())
                .get(0, Boolean.class))
        .isTrue();
    assertSqlState(
        "23514",
        "First-invoice signed success requires a verified event in a later second than consent",
        () ->
            c.setup()
                .execute(
                    "INSERT INTO subscription_first_invoice_success_evidence "
                        + "(request_id, subscription_id, provider_event_id, event_payload_digest, "
                        + "tuple_digest, observed_at) VALUES (?, ?, ?, ?, ?, clock_timestamp())",
                    dispatch.requestId(),
                    checkout.invoice().subscriptionId(),
                    verified.providerEventId(),
                    verified.payloadSha256(),
                    checkout.invoice().digest()));
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(checkout.retainSignedSuccess().requestId()).isEqualTo(dispatch.requestId());
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
  }

  @Test
  void paidJournalRequiresTheOriginalRetainedIntegralPayment() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var success = checkout.signedSuccess();
    String amounts = "\"amount\":2400,\"amount_received\":2400,";
    assertThat(success.payload()).contains(amounts);
    var first =
        checkout.signWebhookPayload(
            success.payload().replace(amounts, "\"amount\":2400.0,\"amount_received\":2400.0,"));
    var firstEvidence = checkout.verifier().verify(first.payload(), first.signature());
    var inbox = new StripeEventInboxRepository(c.dsl());
    in(c, () -> inbox.retainOrReplay(firstEvidence));
    var redelivery = checkout.verifier().verify(success.payload(), success.signature());
    assertThat(redelivery.providerEventId()).isEqualTo(firstEvidence.providerEventId());
    var paidObservation = checkout.provider().observe(checkout.invoice());
    assertThatThrownBy(
            () -> in(c, () -> checkout.payments().retainSignedSuccess(redelivery, paidObservation)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT account_first_invoice_signed_success_retained(?, false)",
                    checkout.invoice().paymentIntentId())
                .get(0, Boolean.class))
        .isTrue();

    var newDelivery =
        checkout.signWebhookPayload(success.payload().replace("evt_", "evt_exact_integral_"));
    var independentlyRetained =
        checkout.verifier().verify(newDelivery.payload(), newDelivery.signature());
    var newObservation = checkout.provider().observe(checkout.invoice());
    var retained =
        in(c, () -> checkout.payments().retainSignedSuccess(independentlyRetained, newObservation));
    assertThat(retained.requestId()).isEqualTo(dispatch.requestId());
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unpaidVetoUsesExactRetainedSuccessIdentity(boolean quotedAmount) throws Exception {
    Context c = context("1043");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var original = checkout.syntheticSignedSuccessAt(f.clock().instant().minusSeconds(60));
    String amounts = "\"amount\":2400,\"amount_received\":2400,";
    assertThat(original.payload()).contains(amounts);
    var signed =
        quotedAmount
            ? checkout.signWebhookPayload(
                original
                    .payload()
                    .replace(amounts, "\"amount\":\"2400\",\"amount_received\":2400,"))
            : original;
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    var inbox = new StripeEventInboxRepository(c.dsl());
    in(c, () -> inbox.retainOrReplay(verified));
    String retainedRows =
        "SELECT provider_event_id, encode(raw_payload, 'hex'), verified_payment_intent::text, "
            + "payload_sha256, xmin::text "
            + "FROM stripe_event_inbox ORDER BY provider_event_id";
    var before = c.setup().fetch(retainedRows);

    var lookup =
        c.setup()
            .fetch(
                "SELECT provider_event_id FROM stripe_first_invoice_success_lookup "
                    + "WHERE livemode = false AND payment_intent_id = ?",
                checkout.invoice().paymentIntentId());
    assertThat(lookup.getValues(0, String.class)).containsExactly(verified.providerEventId());
    assertThat(
            one(
                    c,
                    "SELECT account_first_invoice_signed_success_retained(?, false)",
                    checkout.invoice().paymentIntentId())
                .get(0, Boolean.class))
        .isEqualTo(!quotedAmount);
    assertThat(in(c, () -> inbox.retainOrReplay(verified)).payloadSha256())
        .isEqualTo(verified.payloadSha256());
    assertThat(count(c, "stripe_first_invoice_success_lookup")).isOne();
    assertThat(c.setup().fetch(retainedRows)).isEqualTo(before);
  }

  @Test
  void authorizationExpiryAfterCommittedCommandClaimRetainsImmutableNoSendEvidence() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var observation =
        checkout.claimExpiredBeforePost(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD,
            noSend -> {
              assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
              assertSqlState(
                  "23514",
                  "First-invoice no-send observation is later than the database clock",
                  () ->
                      c.setup()
                          .execute(
                              "INSERT INTO subscription_first_invoice_expired_before_post "
                                  + "(request_id, observed_at) "
                                  + "VALUES (?, clock_timestamp() + INTERVAL '1 day')",
                              noSend.requestId()));
              assertThat(count(c, "subscription_first_invoice_expired_before_post")).isZero();
            });
    var retained =
        one(
            c,
            "SELECT evidence.request_id, evidence.observed_at, claim.claimed_at, auth.valid_until "
                + "FROM subscription_first_invoice_expired_before_post evidence "
                + "JOIN subscription_first_invoice_command_claims claim USING (request_id) "
                + "JOIN subscription_first_invoice_authorizations auth "
                + "USING (authorization_request_id) WHERE evidence.request_id = ?",
            observation.requestId());
    assertThat(retained.get("request_id", UUID.class)).isEqualTo(observation.requestId());
    assertThat(retained.get(1, java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(observation.observedAt());
    assertThat(retained.get(2, java.time.OffsetDateTime.class).toInstant())
        .isBefore(observation.observedAt());
    assertThat(retained.get(3, java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(observation.observedAt());
    assertThat(count(c, "subscription_first_invoice_expired_before_post")).isOne();
    assertThat(checkout.confirmations()).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    assertThat(
            one(
                    c,
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    f.creation().requestId())
                .get("phase", String.class))
        .isEqualTo("AWAITING_PAYMENT");

    for (String sql :
        List.of(
            "UPDATE subscription_first_invoice_expired_before_post SET observed_at = observed_at",
            "DELETE FROM subscription_first_invoice_expired_before_post",
            "TRUNCATE subscription_first_invoice_expired_before_post, subscription_first_invoice_no_send_cancellations")) {
      assertSqlState("23514", () -> c.setup().execute(sql));
    }
  }

  @Test
  void trialUsesRetainedQuoteWithoutTodaysCatalogAndSqlShapedRowsAloneNeverAuthorize() {
    Context c = context("latest");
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

  @ParameterizedTest
  @ValueSource(strings = {"trialing", "active", "past_due", "grace"})
  void populatedPreCompletionSchemaRefusesActivationWithoutRewritingPositiveRows(String status) {
    Context c = context("1040");
    Fixture f = fixture(c);
    retainUnqualifiedPositive(f, status);
    assertThat(c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().status())
        .isEqualTo(status);
    // Controlled schema-valid predecessor data, not a genuine historical signed receipt.
    var before =
        one(
            c,
            "SELECT to_jsonb(s)::text, xmin::text FROM subscription s WHERE subscription_id = ?",
            f.creation().subscriptionId());
    var history = c.setup().fetch("SELECT * FROM subscription_provider_history").intoMaps();
    configuration(c).target("1042").load().migrate();
    List<String> evidenceBefore = firstInvoiceImage(c);
    var flywayBefore =
        c.setup().fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank").intoMaps();
    assertSqlState(
        "23514",
        "Retained positive hosting subscriptions",
        () -> configuration(c).target("1043").load().migrate());
    assertThat(
            c.setup()
                .fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank")
                .intoMaps())
        .isEqualTo(flywayBefore);
    assertThatThrownBy(() -> inspectRetainedPositivePrerequisite(f))
        .hasMessageContaining("HOSTING_ACTIVATION_UNAVAILABLE");
    assertThat(
            one(
                c,
                "SELECT to_jsonb(s)::text, xmin::text FROM subscription s WHERE subscription_id ="
                    + " ?",
                f.creation().subscriptionId()))
        .isEqualTo(before);
    assertThat(c.setup().fetch("SELECT * FROM subscription_provider_history").intoMaps())
        .isEqualTo(history);
    assertThat(firstInvoiceImage(c)).isEqualTo(evidenceBefore);
    assertThatThrownBy(() -> f.service().readCurrent(f.creation().tenantId()))
        .hasMessageContaining("ENTITLEMENT_UNAVAILABLE");
    assertThatThrownBy(() ->
            f.service()
                .reconcile(UUID.randomUUID(), f.creation().requestId(), 2, f.providerId(), null))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class);
    assertThat(f.transport().reads).isZero();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "account_tenant_authority_source_records")).isZero();
  }

  @Test
  void completedAndNegativeSubscriptionsDoNotFailRetainedPositivePrerequisite() {
    Context completedContext = context("latest");
    Fixture completedFixture = fixture(completedContext);
    completedFixture.transport().json = response(completedFixture, "active");
    activate(completedFixture);
    List<String> completedBefore = firstInvoiceImage(completedContext);
    inspectRetainedPositivePrerequisite(completedFixture);
    assertThat(firstInvoiceImage(completedContext)).isEqualTo(completedBefore);

    Context canceledContext = context("1042");
    Fixture canceledFixture = fixture(canceledContext);
    canceledFixture.transport().json = response(canceledFixture, "canceled");
    var canceled = commitInitialProviderCancellation(canceledFixture);
    assertThat(canceled.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(
            canceledContext
                .intents()
                .findCurrentByTenant(canceledFixture.creation().tenantId())
                .orElseThrow()
                .status())
        .isEqualTo("canceled");
    assertThat(count(canceledContext, "subscription_first_invoice_completions")).isZero();

    List<String> retainedBefore = firstInvoiceImage(canceledContext);
    var retainedSubscription =
        one(
            canceledContext,
            "SELECT to_jsonb(s)::text AS row_data, s.xmin::text AS transaction_id"
                + " FROM subscription s WHERE subscription_id = ?",
            canceledFixture.creation().subscriptionId());
    var retainedReceipt =
        one(
            canceledContext,
            "SELECT to_jsonb(r)::text AS row_data, r.xmin::text AS transaction_id"
                + " FROM subscription_lifecycle_receipts r WHERE request_id = ?",
            canceled.requestId());
    var retainedProviderMapping =
        one(
            canceledContext,
            "SELECT to_jsonb(h)::text AS row_data, h.xmin::text AS transaction_id"
                + " FROM subscription_provider_history h WHERE provider_subscription_id = ?",
            canceledFixture.providerId());
    var retainedTerminalResolution =
        one(
            canceledContext,
            "SELECT to_jsonb(r)::text AS row_data, r.xmin::text AS transaction_id"
                + " FROM subscription_provider_terminal_resolutions r WHERE subscription_id = ?",
            canceledFixture.creation().subscriptionId());
    var flyway = configuration(canceledContext).target("1043").load();
    flyway.migrate();

    assertThat(
            canceledContext
                .setup()
                .fetchSingle("SELECT success FROM flyway_schema_history WHERE version = '1043'")
                .get("success", Boolean.class))
        .isTrue();
    assertThat(firstInvoiceImage(canceledContext)).isEqualTo(retainedBefore);
    assertThat(
            one(
                canceledContext,
                "SELECT to_jsonb(s)::text AS row_data, s.xmin::text AS transaction_id"
                    + " FROM subscription s WHERE subscription_id = ?",
                canceledFixture.creation().subscriptionId()))
        .isEqualTo(retainedSubscription);
    assertThat(
            one(
                canceledContext,
                "SELECT to_jsonb(r)::text AS row_data, r.xmin::text AS transaction_id"
                    + " FROM subscription_lifecycle_receipts r WHERE request_id = ?",
                canceled.requestId()))
        .isEqualTo(retainedReceipt);
    assertThat(
            one(
                canceledContext,
                "SELECT to_jsonb(h)::text AS row_data, h.xmin::text AS transaction_id"
                    + " FROM subscription_provider_history h WHERE provider_subscription_id = ?",
                canceledFixture.providerId()))
        .isEqualTo(retainedProviderMapping);
    assertThat(
            one(
                canceledContext,
                "SELECT to_jsonb(r)::text AS row_data, r.xmin::text AS transaction_id"
                    + " FROM subscription_provider_terminal_resolutions r WHERE subscription_id = ?",
                canceledFixture.creation().subscriptionId()))
        .isEqualTo(retainedTerminalResolution);
    inspectRetainedPositivePrerequisite(canceledFixture);
  }

  private static void retainUnqualifiedPositive(Fixture f, String status) {
    Context c = f.context();
    c.tx()
        .executeWithoutResult(s -> {
          int inserted =
              c.dsl()
                  .execute(
                      "INSERT INTO subscription_provider_history (provider_subscription_id,"
                          + " subscription_id, operation_kind, request_id, provider_operation_id,"
                          + " role, effective_at, evidence_digest) VALUES (?, ?,"
                          + " 'SUBSCRIPTION_PROVISIONING', ?, ?, 'canonical', ?::timestamptz, ?)",
                      f.providerId(),
                      f.creation().subscriptionId(),
                      f.creation().requestId(),
                      f.creation().subscriptionProvisioningRequestId(),
                      f.clock().instant().atOffset(ZoneOffset.UTC),
                      DIGEST);
          assertThat(inserted).isOne();
          int updated =
              c.dsl()
                  .execute(
                      "UPDATE subscription SET status = ?, provider_subscription_id = ?,"
                          + " row_version = row_version + 1 WHERE subscription_id = ?",
                      status,
                      f.providerId(),
                      f.creation().subscriptionId());
          assertThat(updated).isOne();
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"trialing", "active", "past_due", "grace"})
  void committedPositiveWithoutCompletionIsRejectedAfterUpgrade(String status) {
    Context c = context("latest");
    Fixture f = fixture(c);
    dispatchedClaim(f);
    List<String> before = firstInvoiceImage(c);
    assertSqlState(
        "23514",
        "Current positive hosting subscription",
        () -> retainUnqualifiedPositive(f, status));
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
    assertThat(c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().status())
        .isEqualTo("provisioning");
  }

  @Test
  void genuineSameTransactionCompletionRemainsImmutableAfterUpgrade() {
    Context c = context("latest");
    Fixture f = fixture(c);
    activate(f);
    assertThat(count(c, "subscription_first_invoice_completions")).isOne();
    assertCompletionRemainsImmutable(c, firstInvoiceImage(c), firstInvoiceCompletionImage(c));
  }

  @Test
  void upgradeRefusesAnExistingWriterThenRefusesItsCommittedCompletionGap() throws Exception {
    Context c = context("1042");
    Fixture existing = fixture(c);
    assertThat(
            c.intents().findCurrentByTenant(existing.creation().tenantId()).orElseThrow().status())
        .isEqualTo("pending");
    dispatchedClaim(existing);
    String migrationSql = retainedPositiveGateMigrationSql();
    try (var connection = c.source().getConnection();
        var sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      c.tx()
          .executeWithoutResult(ignored -> {
            retainUnqualifiedPositive(existing, "active");
            assertThatThrownBy(() -> sql.execute(migrationSql))
                .isInstanceOfSatisfying(
                    SQLException.class,
                    failure -> {
                      assertThat(failure.getSQLState()).isEqualTo("55P03");
                      assertThat(failure.getMessage())
                          .contains("could not obtain lock", "subscription");
                    });
          });
      connection.rollback();
      assertThatThrownBy(() -> sql.execute(migrationSql))
          .isInstanceOfSatisfying(
              SQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains(
                        "Retained positive hosting subscriptions require evidence-preserving resolution before upgrade");
              });
      connection.rollback();
    }
    assertThat(
            c.intents().findCurrentByTenant(existing.creation().tenantId()).orElseThrow().status())
        .isEqualTo("active");
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT count(*) FROM pg_trigger WHERE tgrelid = 'subscription'::regclass "
                        + "AND tgname = 'account_hosting_positive_completion_consistency'")
                .get(0, Long.class))
        .isZero();
  }

  @Test
  void upgradeSerializesConcurrentInsertAndUpdateThenEnforcesFinalCompletion() throws Exception {
    Context c = context("1042");
    Fixture existing = fixture(c);
    dispatchedClaim(existing);
    String writerName = "hosting_gate_" + UUID.randomUUID().toString().replace("-", "");
    try (var workers = Executors.newVirtualThreadPerTaskExecutor();
        var migration = c.source().getConnection()) {
      migration.setAutoCommit(false);
      try (var sql = migration.createStatement()) {
        sql.execute(retainedPositiveGateMigrationSql());
      }
      int migrationPid =
          DSL.using(migration, SQLDialect.POSTGRES)
              .fetchSingle("SELECT pg_backend_pid()")
              .get(0, Integer.class);
      var update =
          workers.submit(() -> {
            assertSqlState(
                "23514",
                "Current positive hosting subscription",
                () ->
                    c.tx()
                        .executeWithoutResult(ignored -> {
                          c.dsl()
                              .execute(
                                  "SELECT set_config('application_name', ?, true), set_config('statement_timeout', '10s', true)",
                                  writerName + "_update");
                          retainUnqualifiedPositive(existing, "active");
                        }));
          });
      var insert =
          workers.submit(() ->
              in(
                  c,
                  () -> {
                    c.dsl()
                        .execute(
                            "SELECT set_config('application_name', ?, true), set_config('statement_timeout', '10s', true)",
                            writerName + "_insert");
                    return fixture(c);
                  }));
      awaitSubscriptionWriterLock(c, writerName + "_update", migrationPid);
      awaitSubscriptionWriterLock(c, writerName + "_insert", migrationPid);
      migration.commit();
      update.get(5, TimeUnit.SECONDS);
      Fixture pending = insert.get(5, TimeUnit.SECONDS);
      assertThat(
              c.intents().findCurrentByTenant(pending.creation().tenantId()).orElseThrow().status())
          .isEqualTo("pending");
      assertThat(
              c.intents()
                  .findCurrentByTenant(existing.creation().tenantId())
                  .orElseThrow()
                  .status())
          .isEqualTo("provisioning");
      assertThat(count(c, "subscription_first_invoice_completions")).isZero();
      // Failed UPDATE cannot leave its inserted provider mapping behind. The successful INSERT
      // is an ordinary pending subscription, not synthesized payment or migration authority.
      assertThat(c.setup().fetchCount(DSL.table("subscription_provider_history"))).isZero();
    }
  }

  @Test
  void signedSuccessWithIntegralDecimalAmountsWaitsForTheExactIntentLock() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    String amounts = "\"amount\":2400,\"amount_received\":2400,";
    String originalPayload = checkout.syntheticSignedSuccess().payload();
    assertThat(originalPayload).contains(amounts);
    var signed =
        checkout.signWebhookPayload(
            originalPayload.replace(amounts, "\"amount\":2400.0,\"amount_received\":2400.00,"));
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    var inbox = new StripeEventInboxRepository(c.dsl());
    String writerName = "signed_intake_" + UUID.randomUUID().toString().replace("-", "");
    StripeEventInboxRecord retained;
    try (var workers = Executors.newVirtualThreadPerTaskExecutor();
        var lock = c.source().getConnection()) {
      lock.setAutoCommit(false);
      var locker = DSL.using(lock, SQLDialect.POSTGRES);
      locker.fetchSingle(
          "SELECT account_lock_first_invoice_intent(?, ?)",
          checkout.invoice().paymentIntentId(),
          checkout.invoice().livemode());
      int lockerPid = locker.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      var receipt =
          workers.submit(() ->
              in(
                  c,
                  () -> {
                    c.dsl()
                        .execute(
                            "SELECT set_config('application_name', ?, true), set_config('statement_timeout', '10s', true)",
                            writerName);
                    return inbox.retainOrReplay(verified);
                  }));
      awaitFirstInvoiceIntentBlockedBy(c, lockerPid);
      assertThat(
              one(
                      c,
                      "SELECT ? = ANY(pg_blocking_pids(pid)) FROM pg_stat_activity "
                          + "WHERE application_name = ?",
                      lockerPid,
                      writerName)
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(count(c, "stripe_event_inbox")).isZero();
      lock.rollback();
      retained = receipt.get(5, TimeUnit.SECONDS);
    }
    assertThat(retained.providerEventId()).isEqualTo(verified.providerEventId());
    assertThat(retained.payloadSha256()).isEqualTo(verified.payloadSha256());
    assertThat(retained.successfulPaymentIntent().amount())
        .isInstanceOf(java.math.BigDecimal.class);
    assertThat(in(c, () -> inbox.retainOrReplay(verified))).isEqualTo(retained);
    assertThat(count(c, "stripe_event_inbox")).isOne();
  }

  private static String retainedPositiveGateMigrationSql() throws java.io.IOException {
    try (var resource =
        Objects.requireNonNull(
            AccountHostingSubscriptionLifecyclePostgresIntegrationTest.class.getResourceAsStream(
                "/db/migration/V1043__hosting_first_invoice_operation_fence.sql"))) {
      return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void awaitSubscriptionWriterLock(Context c, String applicationName, int blockerPid)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    do {
      Boolean waiting =
          c.setup()
              .fetchSingle(
                  "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE application_name = ? "
                      + "AND wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid)))",
                  applicationName,
                  blockerPid)
              .get(0, Boolean.class);
      if (Boolean.TRUE.equals(waiting)) return;
      Thread.sleep(10);
    } while (System.nanoTime() < deadline);
    throw new AssertionError(applicationName + " did not wait for subscription lock " + blockerPid);
  }

  private static void inspectRetainedPositivePrerequisite(Fixture f) {
    Context c = f.context();
    var readOnly = new TransactionTemplate(Objects.requireNonNull(c.tx().getTransactionManager()));
    readOnly.setReadOnly(true);
    readOnly.setTimeout(5);
    readOnly.executeWithoutResult(ignored -> {
      assertThat(c.dsl().fetchSingle("SHOW transaction_read_only").get(0, String.class))
          .isEqualTo("on");
      f.owner().requireNoRetainedPositiveCompletionGaps(2);
    });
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
    Fixture f = fixture(c);
    Fixture unrelated = fixture(c);
    f.transport().json = response(f, "canceled");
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
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    unrelated.creation().requestId())
                .get("released_at"))
        .isNull();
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
  void unpaidCancellationWaitsForOriginalObservationWhenAccountClockIsSlightlyAhead() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        checkout.invoice().subscriptionId(), checkout.invoice().ownerAccountId()));
    one(c, "SELECT pg_sleep_until(?::timestamptz)", f.clock().instant().atOffset(ZoneOffset.UTC));
    f.transport().json = response(f, "canceled");
    f.terminalInvoiceTransport()
        .duringRead(() -> {
          Instant databaseTime =
              one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
          f.clock().advanceToAtLeast(databaseTime.plusMillis(500));
        });

    var result =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, checkout.invoice().creationRequestId(), version, f.providerId());

    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(
            one(
                    c,
                    "SELECT observed_at FROM subscription_first_invoice_unclaimed_unpaid_evidence WHERE cancellation_request_id = ?",
                    cancellationId)
                .get("observed_at", OffsetDateTime.class)
                .toInstant())
        .isEqualTo(f.clock().instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
  }

  @Test
  void unconfirmedProviderReadReplaysTheExactConcurrentUnpaidCancellation() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    UUID creationId = checkout.invoice().creationRequestId();
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        checkout.invoice().subscriptionId(), checkout.invoice().ownerAccountId()));
    one(c, "SELECT pg_sleep_until(?::timestamptz)", f.clock().instant().atOffset(ZoneOffset.UTC));
    f.transport().json = response(f, "canceled");
    var winner =
        new java.util.concurrent.atomic.AtomicReference<
            AccountHostingSubscriptionLifecycleRepository.TransitionResult>();
    f.terminalInvoiceTransport()
        .duringRead(() -> {
          winner.set(
              f.service()
                  .reconcileUnpaidFirstInvoiceCancellation(
                      cancellationId, creationId, version, f.providerId()));
          f.terminalInvoiceTransport().terminalInvoiceStatus("open");
        });

    var replay =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, creationId, version, f.providerId());

    assertThat(winner.get().outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(replay).isEqualTo(winner.get());
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
    assertThat(count(c, "subscription_first_invoice_unclaimed_unpaid_evidence")).isOne();
  }

  @Test
  void unclaimedFirstInvoiceCancellationKeepsAmbiguityHeldThenReleasesExactReservation() {
    Context c = context("1043");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    UUID subscriptionId = checkout.invoice().subscriptionId();
    UUID creationId = checkout.invoice().creationRequestId();
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(subscriptionId, checkout.invoice().ownerAccountId()));
    var linkedCheckout = firstInvoiceImage(c);
    assertSqlState(
        "23514",
        () ->
            c.tx()
                .executeWithoutResult(ignored ->
                    c.dsl()
                        .execute(
                            "UPDATE subscription_provisioning_work SET phase = 'CANCELED', row_version = row_version + 1 WHERE request_id = ?",
                            creationId)));
    var subscriptionGuard =
        one(
            c,
            """
            SELECT tgdeferrable, tginitdeferred, tgfoid = 'account_awaiting_payment_first_invoice_consistency()'::regprocedure AS exact_function
            FROM pg_trigger
            WHERE tgrelid = 'subscription'::regclass
                AND tgname = 'subscription_awaiting_payment_work_consistency'
            """);
    assertThat(subscriptionGuard.get("tgdeferrable", Boolean.class)).isTrue();
    assertThat(subscriptionGuard.get("tginitdeferred", Boolean.class)).isTrue();
    assertThat(subscriptionGuard.get("exact_function", Boolean.class)).isTrue();
    assertSqlState(
        "23514",
        "Provisioning identity, limits or terminal fence rejected",
        () ->
            c.tx()
                .executeWithoutResult(ignored ->
                    c.dsl()
                        .execute(
                            """
                            UPDATE subscription_provisioning_work
                            SET phase = 'BILLING_RECONCILIATION_TERMINAL_FAILURE',
                                row_version = row_version + 1,
                                failure_reason = 'STALLED_WITHOUT_COMMITTED_PROGRESS',
                                terminal_at = clock_timestamp()
                            WHERE request_id = ?
                            """,
                            creationId)));
    assertThat(firstInvoiceImage(c)).isEqualTo(linkedCheckout);
    for (String providerState : List.of("active", "incomplete", "canceled", "incomplete_expired")) {
      f.transport().json = response(f, providerState);
      f.terminalInvoiceTransport().terminalInvoiceStatus("open");
      assertThat(
              f.service()
                  .reconcileUnpaidFirstInvoiceCancellation(
                      cancellationId, creationId, version, f.providerId())
                  .outcome())
          .isEqualTo(Outcome.RECONCILING);
      assertThat(count(c, "subscription_lifecycle_operations")).isZero();
      assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
      assertThat(
              one(
                      c,
                      "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                      creationId)
                  .get("released_at"))
          .isNull();
      assertThat(
              one(
                      c,
                      "SELECT row_version FROM subscription WHERE subscription_id = ?",
                      subscriptionId)
                  .get("row_version", Long.class))
          .isEqualTo(version);
    }

    f.terminalInvoiceTransport().terminalInvoiceStatus("void");
    f.transport().json = response(f, "canceled");
    f.terminalInvoiceTransport().terminalIntentUnassigned(true);
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, creationId, version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(count(c, "subscription_lifecycle_operations")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();

    f.terminalInvoiceTransport().terminalIntentUnassigned(false);
    c.setup()
        .execute(
            """
            CREATE FUNCTION shorten_unclaimed_observation_window() RETURNS trigger
            LANGUAGE plpgsql AS $$
            BEGIN
                NEW.expires_at := NEW.expires_at - interval '1 second';
                RETURN NEW;
            END;
            $$
            """);
    c.setup()
        .execute(
            """
            CREATE TRIGGER zz_shorten_unclaimed_observation_window
            BEFORE INSERT ON subscription_first_invoice_unclaimed_unpaid_evidence
            FOR EACH ROW EXECUTE FUNCTION shorten_unclaimed_observation_window()
            """);
    one(c, "SELECT pg_sleep_until(?::timestamptz)", f.clock().instant().atOffset(ZoneOffset.UTC));
    assertSqlState(
        "23514",
        "Unclaimed first-invoice release requires exact fresh terminal unpaid evidence",
        () ->
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, creationId, version, f.providerId()));
    assertThat(firstInvoiceImage(c)).isEqualTo(linkedCheckout);
    c.setup()
        .execute(
            "DROP TRIGGER zz_shorten_unclaimed_observation_window ON subscription_first_invoice_unclaimed_unpaid_evidence");

    var committed =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, creationId, version, f.providerId());
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    var settled =
        one(
            c,
            "SELECT w.phase, s.status, s.current_receipt_request_id, r.released_at, t.outcome, "
                + "t.evidence_digest, receipt.observation_digest "
                + "FROM subscription s JOIN subscription_provisioning_work w USING (subscription_id) "
                + "JOIN subscription_instrument_reservations r ON r.subscription_id = s.subscription_id "
                + "JOIN subscription_provider_terminal_resolutions t ON t.resolution_id = s.terminal_resolution_id "
                + "AND r.terminal_resolution_id = t.resolution_id "
                + "JOIN subscription_lifecycle_receipts receipt ON receipt.request_id = s.current_receipt_request_id "
                + "WHERE s.subscription_id = ?",
            subscriptionId);
    assertThat(settled.get("phase", String.class)).isEqualTo("CANCELED");
    assertThat(settled.get("status", String.class)).isEqualTo("canceled");
    assertThat(settled.get("current_receipt_request_id", UUID.class)).isEqualTo(cancellationId);
    assertThat(settled.get("released_at")).isNotNull();
    assertThat(settled.get("outcome", String.class)).isEqualTo("CANCELED");
    assertThat(settled.get("evidence_digest", String.class))
        .isEqualTo(settled.get("observation_digest", String.class));
    assertThat(
            one(
                    c,
                    "SELECT raw_status FROM subscription_lifecycle_observations WHERE request_id = ?",
                    cancellationId)
                .get("raw_status", String.class))
        .isEqualTo("canceled");
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(checkout.confirmations()).isZero();
    String invoiceRead = "/v1/invoices/" + checkout.invoice().invoiceId();
    String intentRead = "/v1/payment_intents/" + checkout.invoice().paymentIntentId();
    assertThat(f.terminalInvoiceTransport().readPaths())
        .containsExactly(
            invoiceRead, invoiceRead, invoiceRead, intentRead, invoiceRead, intentRead);
    var current = f.service().readCurrent(f.creation().tenantId());
    assertThat(current.subscriptionStatus()).isEqualTo(Status.CANCELED);
    assertThat(current.gameplayAvailable()).isFalse();
    int providerReads = f.transport().reads;
    int terminalInvoiceReads = f.terminalInvoiceTransport().reads();
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, creationId, version, f.providerId()))
        .isEqualTo(committed);
    assertThat(f.transport().reads).isEqualTo(providerReads);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
    assertThat(f.terminalInvoiceTransport().reads()).isEqualTo(terminalInvoiceReads);
  }

  @Test
  void naturallyExpiredUnclaimedFirstInvoiceReleasesOnlyWithExactTerminalProof() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoiceWithCaptureTime(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            () -> databaseClock(c).minus(Duration.ofHours(23)).plusSeconds(8));
    var invoice = checkout.invoice();
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(invoice.subscriptionId(), invoice.ownerAccountId()));
    f.transport().json = naturalExpiryResponse(f, invoice);
    assertThat(databaseClock(c)).isBefore(invoice.expiresAt());
    assertThat(f.clock().instant()).isBefore(invoice.expiresAt());

    var premature =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, invoice.creationRequestId(), version, f.providerId());
    assertThat(premature.outcome()).isEqualTo(Outcome.RECONCILING);
    assertThat(f.terminalInvoiceTransport().reads()).isZero();
    assertUnpaidCancellationHeld(c, invoice.creationRequestId());

    awaitNaturalExpiry(c, f, invoice);
    f.terminalInvoiceTransport().terminalInvoiceStatus("open");
    var incomplete =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, invoice.creationRequestId(), version, f.providerId());
    assertThat(incomplete.outcome()).isEqualTo(Outcome.RECONCILING);
    assertUnpaidCancellationHeld(c, invoice.creationRequestId());

    assertThat(
            c.setup()
                .execute(
                    "UPDATE payment_instrument SET row_version = row_version + 1,"
                        + " change_request_id = gen_random_uuid(), display_last_four = '4444'"
                        + " WHERE instrument_uuid = ? AND provider_payment_method_id = ?",
                    invoice.paymentInstrumentId(),
                    invoice.providerPaymentMethodId()))
        .isOne();
    assertUnpaidCancellationHeld(c, invoice.creationRequestId());

    f.terminalInvoiceTransport().terminalInvoiceStatus("void");
    var committed =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, invoice.creationRequestId(), version, f.providerId());
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    var retained = assertNaturalExpiryReceipt(c, cancellationId, invoice);
    assertThat(count(c, "subscription_first_invoice_unclaimed_unpaid_evidence")).isOne();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(f.terminalInvoiceTransport().readPaths())
        .containsExactly(
            "/v1/invoices/" + invoice.invoiceId(),
            "/v1/invoices/" + invoice.invoiceId(),
            "/v1/payment_intents/" + invoice.paymentIntentId());

    var current = f.service().readCurrent(f.creation().tenantId());
    assertThat(current.subscriptionStatus()).isEqualTo(Status.CANCELED);
    assertThat(current.gameplayAvailable()).isFalse();

    int subscriptionReads = f.transport().reads;
    int invoiceAndIntentReads = f.terminalInvoiceTransport().reads();
    f.clock().advance(Duration.ofSeconds(30));
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, invoice.creationRequestId(), version, f.providerId()))
        .isEqualTo(committed);
    assertThat(f.transport().reads).isEqualTo(subscriptionReads);
    assertThat(f.terminalInvoiceTransport().reads()).isEqualTo(invoiceAndIntentReads);
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
    assertThat(checkout.confirmations()).isZero();
    assertThat(assertNaturalExpiryReceipt(c, cancellationId, invoice)).isEqualTo(retained);
    assertThat(count(c, "subscription_lifecycle_receipts")).isOne();
  }

  private static void assertUnpaidCancellationHeld(Context c, UUID creationId) {
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    creationId)
                .get(0))
        .isNull();
  }

  private static org.jooq.Record assertNaturalExpiryReceipt(
      Context c, UUID cancellationId, AccountHostingFirstInvoicePayment invoice) {
    var retained =
        one(
            c,
            """
            SELECT o.raw_status, convert_from(o.payload, 'UTF8')::jsonb->>'providerStatus' AS payload_status,
                o.period_start, o.period_end, o.read_started_at, o.evidence_digest, s.status, w.phase, t.outcome, r.released_at
            FROM subscription_lifecycle_receipts receipt
            JOIN subscription_lifecycle_observations o ON o.attempt_id = receipt.attempt_id
                AND o.request_id = receipt.request_id AND o.evidence_digest = receipt.observation_digest
            JOIN subscription s ON s.subscription_id = receipt.subscription_id
                AND s.current_receipt_request_id = receipt.request_id
            JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
            JOIN subscription_provider_terminal_resolutions t ON t.resolution_id = s.terminal_resolution_id
                AND t.evidence_digest = o.evidence_digest
            JOIN subscription_instrument_reservations r ON r.subscription_id = s.subscription_id
                AND r.terminal_resolution_id = t.resolution_id
            WHERE receipt.request_id = ?
            """,
            cancellationId);
    assertThat(retained.get("raw_status", String.class)).isEqualTo("incomplete_expired");
    assertThat(retained.get("payload_status", String.class)).isEqualTo("incomplete_expired");
    assertThat(retained.get("period_start")).isNull();
    assertThat(retained.get("period_end")).isNull();
    assertThat(retained.get("read_started_at", OffsetDateTime.class).toInstant())
        .isAfterOrEqualTo(invoice.expiresAt());
    assertThat(retained.get("status", String.class)).isEqualTo("canceled");
    assertThat(retained.get("phase", String.class)).isEqualTo("CANCELED");
    assertThat(retained.get("outcome", String.class)).isEqualTo("CANCELED");
    assertThat(retained.get("released_at")).isNotNull();
    return retained;
  }

  private static Instant databaseClock(Context c) {
    return one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
  }

  private static void awaitNaturalExpiry(
      Context c, Fixture f, AccountHostingFirstInvoicePayment invoice) {
    c.tx()
        .executeWithoutResult(ignored -> {
          c.dsl().execute("SET LOCAL statement_timeout = '40s'");
          c.dsl()
              .fetchOne(
                  "SELECT pg_sleep_until(?::timestamptz)",
                  invoice.expiresAt().plusMillis(250).atOffset(ZoneOffset.UTC));
        });
    Instant afterExpiry = databaseClock(c);
    assertThat(afterExpiry).isAfter(invoice.expiresAt());
    f.clock().advanceToAtLeast(afterExpiry);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "0, false, true",
    "5, false, true",
    "0, true, true",
    "5, true, true",
    "5, true, false"
  })
  void terminalSourceCutoffRollsBackFreshOwnerCommitAndPreservesExactReplay(
      int subscriptionReadAdvanceSeconds, boolean deferToDatabaseCommit, boolean claimed) {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    if (claimed) {
      checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    }
    UUID creationId = f.creation().requestId();
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        f.creation().subscriptionId(), checkout.invoice().ownerAccountId()));
    f.transport().json = response(f, "canceled");
    f.clock()
        .advanceToAtLeast(
            one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant());
    if (subscriptionReadAdvanceSeconds > 0) {
      f.transport().duringRead =
          () ->
              advanceWithDatabaseTime(
                  c, f.clock(), Duration.ofSeconds(subscriptionReadAdvanceSeconds));
    }
    var initialImage = firstInvoiceImage(c);
    var remainingUnpaidFreshness = new AtomicReference<Duration>();
    var transactions =
        new DataSourceTransactionManager(c.source()) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void prepareSynchronization(
              DefaultTransactionStatus status, TransactionDefinition definition) {
            super.prepareSynchronization(status, definition);
            if (definition.getIsolationLevel() != TransactionDefinition.ISOLATION_READ_COMMITTED)
              return;
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                  private Instant subscriptionCutoff;
                  private Instant unpaidCutoff;

                  @Override
                  public int getOrder() {
                    return Ordered.HIGHEST_PRECEDENCE;
                  }

                  @Override
                  public void beforeCommit(boolean readOnly) {
                    assertThat(
                            c.dsl()
                                .fetchExists(
                                    DSL.selectOne()
                                        .from("subscription_lifecycle_receipts")
                                        .where("request_id = ?", cancellationId)))
                        .isTrue();
                    var sourceCutoffs =
                        c.dsl()
                            .fetchSingle(
                                "SELECT observation.read_started_at + operation.observation_age_millis * INTERVAL '1 millisecond' AS subscription_cutoff, "
                                    + "COALESCE(claimed.read_started_at, unclaimed.read_started_at) + operation.observation_age_millis * INTERVAL '1 millisecond' AS unpaid_cutoff "
                                    + "FROM subscription_lifecycle_receipts receipt "
                                    + "JOIN subscription_lifecycle_operations operation ON operation.request_id = receipt.request_id "
                                    + "JOIN subscription_lifecycle_observations observation ON observation.request_id = receipt.request_id AND observation.attempt_id = receipt.attempt_id AND observation.evidence_digest = receipt.observation_digest "
                                    + "LEFT JOIN subscription_first_invoice_no_send_cancellations claimed ON claimed.cancellation_request_id = receipt.request_id "
                                    + "LEFT JOIN subscription_first_invoice_unclaimed_unpaid_evidence unclaimed ON (unclaimed.cancellation_request_id, unclaimed.attempt_id) = (receipt.request_id, receipt.attempt_id) "
                                    + "WHERE receipt.request_id = ?",
                                cancellationId);
                    subscriptionCutoff =
                        sourceCutoffs.get("subscription_cutoff", OffsetDateTime.class).toInstant();
                    unpaidCutoff =
                        sourceCutoffs.get("unpaid_cutoff", OffsetDateTime.class).toInstant();
                    assertThat(subscriptionCutoff).isBeforeOrEqualTo(unpaidCutoff);
                    if (subscriptionReadAdvanceSeconds > 0) {
                      assertThat(subscriptionCutoff).isBefore(unpaidCutoff);
                    }
                    assertThat(
                            c.dsl()
                                .fetchSingle("SELECT clock_timestamp()")
                                .get(0, OffsetDateTime.class)
                                .toInstant())
                        .isBefore(subscriptionCutoff);
                    if (!deferToDatabaseCommit) waitUntil(subscriptionCutoff);
                  }

                  @Override
                  public void beforeCompletion() {
                    if (deferToDatabaseCommit && subscriptionCutoff != null) {
                      waitUntil(subscriptionCutoff);
                      if (subscriptionReadAdvanceSeconds > 0) {
                        Instant databaseTime =
                            c.dsl()
                                .fetchSingle("SELECT clock_timestamp()")
                                .get(0, OffsetDateTime.class)
                                .toInstant();
                        remainingUnpaidFreshness.set(Duration.between(databaseTime, unpaidCutoff));
                      }
                    }
                  }

                  private void waitUntil(Instant cutoff) {
                    c.dsl()
                        .execute(
                            "SELECT pg_sleep_until(?::timestamptz)",
                            cutoff.atOffset(ZoneOffset.UTC));
                  }
                });
          }
        };
    var service =
        new AccountHostingSubscriptionLifecycleService(
            f.owner(),
            f.observer(),
            transactions,
            new StripeHostingFirstInvoicePaymentClient(
                new com.stripe.StripeClient(f.terminalInvoiceTransport()),
                f.clock(),
                Duration.ofMillis(250),
                Duration.ofSeconds(1)));

    var refusal =
        assertThatThrownBy(() ->
            service.reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, creationId, version, f.providerId()));
    if (deferToDatabaseCommit) {
      if (subscriptionReadAdvanceSeconds > 0) {
        assertThat(remainingUnpaidFreshness.get()).isPositive();
      }
      refusal
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(failure.getMessage())
                    .contains(
                        claimed
                            ? "Claimed first-invoice unpaid observation expired before database commit"
                            : "Unclaimed first-invoice release requires exact fresh terminal unpaid evidence");
              });
    } else {
      refusal
          .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
          .hasMessage("Terminal unpaid first-invoice observation expired before owner commit");
    }
    assertThat(firstInvoiceImage(c)).isEqualTo(initialImage);
    assertThat(count(c, "subscription_lifecycle_operations")).isZero();
    assertThat(count(c, "subscription_lifecycle_receipts")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();

    f.clock()
        .advanceToAtLeast(
            one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant());
    var committed =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, creationId, version, f.providerId());
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    int providerReads = f.transport().reads;
    int terminalReads = f.terminalInvoiceTransport().readPaths().size();
    f.clock().advance(Duration.ofSeconds(16));
    assertThat(
            service.reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, creationId, version, f.providerId()))
        .isEqualTo(committed);
    assertThat(f.transport().reads).isEqualTo(providerReads);
    assertThat(f.terminalInvoiceTransport().readPaths()).hasSize(terminalReads);
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true"})
  void exactTerminalInvoiceAndIntentSettleOnlyClaimWithRetainedNoSendWitness(
      boolean unassignedMethod, boolean naturalExpiry) {
    Context c = context("latest");
    Fixture f = fixture(c);
    Instant providerCreatedAt =
        naturalExpiry
            ? databaseClock(c).minus(Duration.ofHours(23)).plusSeconds(25)
            : f.creation().createdAt();
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            providerCreatedAt);
    var witness =
        checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var witnessImage =
        c.setup()
            .fetch(
                "SELECT request_id, observed_at FROM subscription_first_invoice_expired_before_post "
                    + "WHERE request_id = ?",
                witness.requestId())
            .intoMaps();
    var claimImage =
        c.setup()
            .fetch(
                "SELECT * FROM subscription_first_invoice_command_claims WHERE request_id = ?",
                witness.requestId())
            .intoMaps();
    assertThat(
            one(
                    c,
                    "SELECT original_creation_proven FROM subscription_first_invoice_expired_before_post WHERE request_id = ?",
                    witness.requestId())
                .get(0, Boolean.class))
        .isTrue();
    assertThat(witnessImage).hasSize(1);
    assertThat(claimImage).hasSize(1);
    assertThat(
            one(
                    c,
                    "SELECT transport_budget_millis FROM subscription_first_invoice_command_claims WHERE request_id = ?",
                    witness.requestId())
                .get("transport_budget_millis", Long.class))
        .isBetween(1L, 4_294_967_294L);
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
    assertThat(checkout.confirmations()).isZero();
    assertThat(count(c, "subscription_first_invoice_no_send_cancellations")).isZero();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        f.creation().subscriptionId(), checkout.invoice().ownerAccountId()));
    UUID cancellationId = UUID.randomUUID();
    String invoiceRead = "/v1/invoices/" + checkout.invoice().invoiceId();
    String intentRead = "/v1/payment_intents/" + checkout.invoice().paymentIntentId();
    var expectedTerminalReads = new ArrayList<String>();
    if (naturalExpiry) {
      awaitNaturalExpiry(c, f, checkout.invoice());
      f.transport().json = naturalExpiryResponse(f, checkout.invoice());
      f.terminalInvoiceTransport().terminalIntentUnassigned(true);
      var missingMethod =
          f.service()
              .reconcileUnpaidFirstInvoiceCancellation(
                  cancellationId, f.creation().requestId(), version, f.providerId());
      assertThat(missingMethod.outcome()).isEqualTo(Outcome.RECONCILING);
      assertUnpaidCancellationHeld(c, f.creation().requestId());
      assertThat(count(c, "subscription_first_invoice_no_send_cancellations")).isZero();
      assertThat(f.terminalInvoiceTransport().readPaths()).containsExactly(invoiceRead);
      expectedTerminalReads.add(invoiceRead);
    } else {
      f.transport().json = response(f, "canceled");
    }

    f.terminalInvoiceTransport().terminalIntentUnassigned(unassignedMethod);
    var committed =
        f.service()
            .reconcileUnpaidFirstInvoiceCancellation(
                cancellationId, f.creation().requestId(), version, f.providerId());

    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    if (naturalExpiry) assertNaturalExpiryReceipt(c, committed.requestId(), checkout.invoice());
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT j.confirmation_request_id FROM subscription_first_invoice_no_send_cancellations j "
                        + "JOIN subscription_lifecycle_receipts r ON r.request_id = j.cancellation_request_id "
                        + "AND r.committed_transaction_id = j.created_transaction_id "
                        + "WHERE r.request_id = ?",
                    committed.requestId())
                .get("confirmation_request_id", UUID.class))
        .isEqualTo(witness.requestId());
    assertThat(
            c.setup()
                .fetch(
                    "SELECT request_id, observed_at FROM subscription_first_invoice_expired_before_post "
                        + "WHERE request_id = ?",
                    witness.requestId())
                .intoMaps())
        .isEqualTo(witnessImage);
    assertThat(
            c.setup()
                .fetch(
                    "SELECT * FROM subscription_first_invoice_command_claims WHERE request_id = ?",
                    witness.requestId())
                .intoMaps())
        .isEqualTo(claimImage);
    var settlement =
        one(
            c,
            "SELECT w.phase, s.status, s.current_receipt_request_id, r.released_at, "
                + "r.terminal_resolution_id = t.resolution_id AS exact_release "
                + "FROM subscription s JOIN subscription_provisioning_work w USING (subscription_id) "
                + "JOIN subscription_instrument_reservations r ON r.subscription_id = s.subscription_id "
                + "JOIN subscription_provider_terminal_resolutions t ON t.resolution_id = s.terminal_resolution_id "
                + "WHERE s.subscription_id = ?",
            f.creation().subscriptionId());
    assertThat(settlement.get("phase", String.class)).isEqualTo("CANCELED");
    assertThat(settlement.get("status", String.class)).isEqualTo("canceled");
    assertThat(settlement.get("current_receipt_request_id", UUID.class))
        .isEqualTo(committed.requestId());
    assertThat(settlement.get("released_at")).isNotNull();
    assertThat(settlement.get("exact_release", Boolean.class)).isTrue();
    expectedTerminalReads.add(invoiceRead);
    expectedTerminalReads.add(intentRead);
    assertThat(f.terminalInvoiceTransport().readPaths())
        .containsExactlyElementsOf(expectedTerminalReads);
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
    int subscriptionReads = f.transport().reads;
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    committed.requestId(), f.creation().requestId(), version, f.providerId()))
        .isEqualTo(committed);
    assertThat(f.transport().reads).isEqualTo(subscriptionReads);
    assertThat(f.terminalInvoiceTransport().readPaths())
        .containsExactlyElementsOf(expectedTerminalReads);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
  }

  @ParameterizedTest
  @ValueSource(strings = {"canceled", "incomplete_expired"})
  void nonExactTerminalInvoiceOrIntentEvidenceRetainsHoldAndNeverPosts(String providerStatus) {
    boolean naturalExpiry = providerStatus.equals("incomplete_expired");
    record TerminalEvidenceCase(
        String failure,
        Context context,
        Fixture fixture,
        AccountHostingFirstInvoicePayment invoice,
        long version) {}
    var cases = new ArrayList<TerminalEvidenceCase>();
    for (String failure : List.of("nonvoid-invoice", "live-intent", "wrong-intent", "received")) {
      Context c = context("latest");
      Fixture f = fixture(c);
      Instant providerCreatedAt =
          naturalExpiry
              ? databaseClock(c).minus(Duration.ofHours(23)).plusSeconds(25)
              : f.creation().createdAt();
      var checkout =
          CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
              invoiceCheckoutDirectory,
              c.source(),
              c.dsl(),
              c.tx(),
              f.creation(),
              f.instrument(),
              f.providerId(),
              f.clock(),
              f.owner(),
              providerCreatedAt);
      var witness =
          checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
      assertThat(
              one(
                      c,
                      "SELECT claim.created_transaction_id <> marker.created_transaction_id "
                          + "FROM subscription_first_invoice_command_claims claim "
                          + "JOIN subscription_first_invoice_expired_before_post marker USING (request_id) "
                          + "WHERE request_id = ?",
                      witness.requestId())
                  .get(0, Boolean.class))
          .isTrue();
      long version =
          in(
              c,
              () ->
                  checkout
                      .payments()
                      .ownerRowVersion(
                          f.creation().subscriptionId(), checkout.invoice().ownerAccountId()));
      cases.add(new TerminalEvidenceCase(failure, c, f, checkout.invoice(), version));
    }
    if (naturalExpiry) {
      var latest =
          cases.stream().max(Comparator.comparing(c -> c.invoice().expiresAt())).orElseThrow();
      awaitNaturalExpiry(latest.context(), latest.fixture(), latest.invoice());
    }
    for (var scenario : cases) {
      String failure = scenario.failure();
      Context c = scenario.context();
      Fixture f = scenario.fixture();
      UUID cancellationId = UUID.randomUUID();
      if (naturalExpiry) {
        Instant afterExpiry = databaseClock(c);
        assertThat(afterExpiry).isAfter(scenario.invoice().expiresAt());
        f.clock().advanceToAtLeast(afterExpiry);
        f.transport().json = naturalExpiryResponse(f, scenario.invoice());
      } else {
        f.transport().json = response(f, providerStatus);
      }
      switch (failure) {
        case "nonvoid-invoice" -> f.terminalInvoiceTransport().terminalInvoiceStatus("open");
        case "live-intent" ->
            f.terminalInvoiceTransport().terminalIntentStatus("requires_confirmation");
        case "wrong-intent" ->
            f.terminalInvoiceTransport().terminalIntentId("pi_wrong_controlled_binding");
        case "received" -> f.terminalInvoiceTransport().terminalAmounts(0, 2400, 1);
        default -> throw new AssertionError("Unexpected terminal evidence case: " + failure);
      }

      assertThat(
              f.service()
                  .reconcileUnpaidFirstInvoiceCancellation(
                      cancellationId, f.creation().requestId(), scenario.version(), f.providerId())
                  .outcome())
          .isEqualTo(Outcome.RECONCILING);
      assertThat(count(c, "subscription_lifecycle_operations")).isZero();
      assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
      assertThat(count(c, "subscription_first_invoice_completions")).isZero();
      assertThat(
              one(
                      c,
                      "SELECT released_at FROM subscription_instrument_reservations WHERE"
                          + " request_id = ?",
                      f.creation().requestId())
                  .get("released_at"))
          .isNull();
      int expectedReads = failure.equals("wrong-intent") ? 2 : 1;
      assertThat(f.terminalInvoiceTransport().reads()).isEqualTo(expectedReads);
      assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
      var expectedPaths =
          new ArrayList<>(
              List.of(
                  "/v1/invoices/in_" + f.creation().subscriptionId().toString().replace("-", "")));
      if (failure.equals("wrong-intent"))
        expectedPaths.add(
            "/v1/payment_intents/pi_" + f.creation().subscriptionId().toString().replace("-", ""));
      assertThat(f.terminalInvoiceTransport().readPaths()).containsExactlyElementsOf(expectedPaths);
    }
  }

  @Test
  void expiredCancellationCaptureKeepsExactInvoiceReservationHeld() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var witness =
        checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(witness.requestId()).isNotNull();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        f.creation().subscriptionId(), checkout.invoice().ownerAccountId()));
    f.transport().json = response(f, "canceled");
    f.clock()
        .advanceToAtLeast(
            one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant());
    UUID cancellationId = UUID.randomUUID();
    f.terminalInvoiceTransport()
        .duringRead(() -> advanceWithDatabaseTime(c, f.clock(), Duration.ofSeconds(11)));

    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(count(c, "subscription_lifecycle_operations")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isOne();
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
  }

  private static void advanceWithDatabaseTime(Context c, MutableClock clock, Duration elapsed) {
    one(
        c,
        "SELECT pg_sleep_until(?::timestamptz)",
        clock.instant().plus(elapsed).atOffset(ZoneOffset.UTC));
    clock.advanceToAtLeast(
        one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant());
  }

  @Test
  void firstAuthenticatedReceiptBeforeCaptureStaysUnqualifiedAfterRedelivery() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var capturedAt =
        one(
                c,
                "SELECT captured_at FROM subscription_first_invoices WHERE subscription_id = ?",
                checkout.invoice().subscriptionId())
            .get("captured_at", java.time.OffsetDateTime.class)
            .toInstant();
    var receiptClock = new MutableClock(capturedAt.minusMillis(1));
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
            checkout.verifierForReadback(receiptClock),
            f.service(),
            new DataSourceTransactionManager(c.source()));
    var before = firstInvoiceImage(c);
    advanceWithDatabaseTime(c, f.clock(), Duration.ZERO);
    var signed = checkout.syntheticSignedSuccessAt(capturedAt.minusSeconds(1));
    assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
        .isEqualTo("RECONCILING");
    receiptClock.advanceToAtLeast(f.clock().instant());
    assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
        .isEqualTo("RECONCILING");
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
    assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
    assertThat(count(c, "subscription_first_invoice_unconsented_paid_events")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(count(c, "stripe_event_inbox")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();

    // Keep the original receipt before consent; epoch-second values may be equal.
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    var originalReceivedAt =
        one(
                c,
                "SELECT received_at FROM stripe_event_inbox WHERE provider_event_id = ?",
                verified.providerEventId())
            .get("received_at", java.time.OffsetDateTime.class);
    f.clock()
        .advanceToAtLeast(
            Instant.ofEpochSecond(verified.eventCreatedAtEpochSeconds()).plusSeconds(2));
    var providerReads = checkout.providerReads();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        checkout.invoice().subscriptionId(), checkout.invoice().ownerAccountId()));
    assertThatThrownBy(() ->
            checkout.prepareConfirmationDispatch(
                CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD))
        .isInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained.class);
    assertThat(originalReceivedAt.toInstant()).isBefore(capturedAt);
    assertThat(checkout.confirmations()).isZero();
    assertThat(checkout.providerReads()).isEqualTo(providerReads);

    assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
        .isEqualTo("RECONCILING");
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
    assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
    assertThat(count(c, "subscription_first_invoice_unconsented_paid_events")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(count(c, "stripe_event_inbox")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT received_at FROM stripe_event_inbox WHERE provider_event_id = ?",
                    verified.providerEventId())
                .get("received_at", java.time.OffsetDateTime.class))
        .isEqualTo(originalReceivedAt);
    assertThat(
            one(
                    c,
                    "SELECT processing_status FROM stripe_event_inbox WHERE provider_event_id = ?",
                    verified.providerEventId())
                .get("processing_status", String.class))
        .isEqualTo("PENDING");
    assertThat(checkout.confirmations()).isZero();
    assertThat(checkout.providerReads()).isEqualTo(providerReads);
    advanceWithDatabaseTime(c, f.clock(), Duration.ZERO);
    f.transport().json = response(f, "canceled");
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    UUID.randomUUID(), f.creation().requestId(), version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(firstInvoiceImage(c)).isEqualTo(before);
    assertThat(count(c, "subscription_lifecycle_operations")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
  }

  @Test
  void firstInvoiceCaptureWaitsForExactSignedIntakeBeforeItsMappingExists() throws Exception {
    Context c = context("latest");
    var signer = prepareFirstInvoice(fixture(c));
    Fixture f = fixture(c);
    String intentSuffix = f.creation().subscriptionId().toString().replace("-", "");
    var signed =
        signer.signWebhookPayload(
            signer
                .syntheticSignedSuccess()
                .payload()
                .replace(signer.invoice().paymentIntentId().substring(3), intentSuffix)
                .replace(signer.invoice().providerCustomerId(), f.creation().providerCustomerId())
                .replace(
                    signer.invoice().providerPaymentMethodId(),
                    f.instrument().providerPaymentMethodId()));
    var verified = signer.verifier().verify(signed.payload(), signed.signature());
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var capture =
          in(
              c,
              () -> {
                assertThat(
                        one(
                                c,
                                "SELECT count(*) FROM subscription_first_invoices"
                                    + " WHERE subscription_id = ?",
                                f.creation().subscriptionId())
                            .get(0, Long.class))
                    .isZero();
                new StripeEventInboxRepository(c.dsl()).retainOrReplay(verified);
                int intakePid =
                    c.dsl().fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
                var pendingCapture = workers.submit(() -> prepareFirstInvoice(f));
                awaitFirstInvoiceIntentBlockedBy(c, intakePid);
                return pendingCapture;
              });
      var retained = capture.get(5, TimeUnit.SECONDS);
      assertThat(retained.invoice().paymentIntentId()).isEqualTo("pi_" + intentSuffix);
      assertThat(retained.confirmations()).isZero();
    }

    f.transport().json = response(f, "canceled");
    long capturedVersion =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    UUID.randomUUID(), f.creation().requestId(), capturedVersion, f.providerId())
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(count(c, "stripe_event_inbox")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations"
                        + " WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
  }

  @Test
  void verifiedPaidInboxEventRetainedDuringProviderReadWinsBeforeCancellationApply()
      throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    var witness =
        checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(witness.requestId()).isNotNull();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        f.creation().subscriptionId(), checkout.invoice().ownerAccountId()));
    var signed = checkout.syntheticSignedSuccess();
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    f.transport().json = response(f, "canceled");
    var providerRead = new CountDownLatch(1);
    var continueProviderRead = new CountDownLatch(1);
    f.terminalInvoiceTransport()
        .duringRead(() -> {
          providerRead.countDown();
          await(continueProviderRead);
        });

    UUID cancellationId = UUID.randomUUID();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var cancellation =
          workers.submit(() ->
              f.service()
                  .reconcileUnpaidFirstInvoiceCancellation(
                      cancellationId, f.creation().requestId(), version, f.providerId()));
      try {
        await(providerRead);
        in(
            c,
            () -> {
              int intakePid = c.dsl().fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
              // The inbox insert's trigger holds the matching intent lock until commit.
              var retained = new StripeEventInboxRepository(c.dsl()).retainOrReplay(verified);
              assertThat(count(c, "stripe_event_inbox")).isZero();
              continueProviderRead.countDown();
              awaitFirstInvoiceIntentBlockedBy(c, intakePid);
              return retained;
            });
      } finally {
        continueProviderRead.countDown();
      }
      assertThat(cancellation.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RECONCILING);
    }
    assertThat(
            one(
                    c,
                    "SELECT count(*) FROM subscription_lifecycle_receipts WHERE request_id = ?",
                    cancellationId)
                .get(0, Long.class))
        .isZero();
    assertThat(count(c, "subscription_lifecycle_operations")).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT processing_status FROM stripe_event_inbox WHERE provider_event_id = ?",
                    verified.providerEventId())
                .get("processing_status", String.class))
        .isEqualTo("PENDING");
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
    assertThat(f.terminalInvoiceTransport().readPaths())
        .containsExactly(
            "/v1/invoices/in_" + f.creation().subscriptionId().toString().replace("-", ""),
            "/v1/payment_intents/pi_" + f.creation().subscriptionId().toString().replace("-", ""));
    assertThat(f.terminalInvoiceTransport().confirmations()).isZero();
  }

  private static void awaitFirstInvoiceIntentBlockedBy(Context c, int intakePid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    do {
      if (Boolean.TRUE.equals(
          one(
                  c,
                  "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' "
                      + "AND NOT granted AND ? = ANY(pg_blocking_pids(pid)))",
                  intakePid)
              .get(0, Boolean.class))) {
        return;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(
            "Interrupted while observing the first-invoice intent wait", interrupted);
      }
    } while (System.nanoTime() < deadline);
    throw new AssertionError(
        "The first-invoice operation did not wait on the signed intake intent lock");
  }

  private CanonicalHostingSubscriptionTestFixture.FirstInvoiceCheckout prepareFirstInvoice(
      Fixture f) {
    Context c = f.context();
    return CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
        invoiceCheckoutDirectory,
        c.source(),
        c.dsl(),
        c.tx(),
        f.creation(),
        f.instrument(),
        f.providerId(),
        f.clock(),
        f.owner());
  }

  @Test
  void claimedFirstInvoiceCannotReleaseThroughUnpaidCancellation() {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var claimed = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(count(c, "subscription_first_invoice_command_claims")).isOne();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    f.transport().json = response(f, "canceled");
    assertThatThrownBy(() ->
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    UUID.randomUUID(),
                    f.creation().requestId(),
                    claimed.expectedRowVersion(),
                    f.providerId()))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
        .hasMessageContaining("unclaimed unpaid");
    assertThat(f.transport().reads).isZero();
    assertThat(count(c, "subscription_provider_terminal_resolutions")).isZero();
    assertThat(
            one(
                    c,
                    "SELECT released_at FROM subscription_instrument_reservations WHERE request_id = ?",
                    f.creation().requestId())
                .get("released_at"))
        .isNull();
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "true, true"})
  void lateSignedPaymentAfterUnpaidCancellationRetainsOneOperatorConflict(
      boolean noSendWitness, boolean naturalExpiry) throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    Instant databaseNow =
        one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
    Instant providerSubscriptionCreatedAt = databaseNow.minus(Duration.ofHours(23)).plusSeconds(30);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner(),
            providerSubscriptionCreatedAt);
    assertThat(checkout.invoice().expiresAt())
        .isEqualTo(
            Instant.ofEpochSecond(providerSubscriptionCreatedAt.getEpochSecond())
                .plus(Duration.ofHours(23)));
    UUID confirmationRequestId;
    long expectedRowVersion;
    if (noSendWitness) {
      var witness =
          checkout.claimExpiredBeforePost(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
      confirmationRequestId = witness.requestId();
      expectedRowVersion =
          in(
              c,
              () ->
                  checkout
                      .payments()
                      .ownerRowVersion(
                          checkout.invoice().subscriptionId(),
                          checkout.invoice().ownerAccountId()));
    } else {
      Instant consentSecond = Instant.ofEpochSecond(f.clock().instant().getEpochSecond() + 1);
      f.clock().advanceToAtLeast(consentSecond.plusMillis(500));
      var dispatch =
          checkout.prepareConfirmationDispatch(
              CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
      confirmationRequestId = dispatch.requestId();
      expectedRowVersion = dispatch.expectedRowVersion();
    }
    // The controlled clock can start ahead of PostgreSQL in a fast fixture setup.
    one(c, "SELECT pg_sleep_until(?::timestamptz)", f.clock().instant().atOffset(ZoneOffset.UTC));
    UUID cancellationId = UUID.randomUUID();
    if (naturalExpiry) {
      awaitNaturalExpiry(c, f, checkout.invoice());
      f.transport().json = naturalExpiryResponse(f, checkout.invoice());
    } else {
      f.transport().json = response(f, "canceled");
    }
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), expectedRowVersion, f.providerId())
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    if (naturalExpiry) assertNaturalExpiryReceipt(c, cancellationId, checkout.invoice());
    assertThat(
            one(
                    c,
                    "SELECT current_receipt_request_id FROM subscription WHERE subscription_id = ?",
                    checkout.invoice().subscriptionId())
                .get("current_receipt_request_id", UUID.class))
        .isEqualTo(cancellationId);
    List<String> canceledImage = firstInvoiceImage(c);
    int providerReads = f.transport().reads;
    long canceledVersion =
        c.intents().findCurrentByTenant(f.creation().tenantId()).orElseThrow().rowVersion();
    assertThatThrownBy(() ->
            f.service()
                .reconcile(
                    UUID.randomUUID(),
                    f.creation().requestId(),
                    canceledVersion,
                    f.providerId(),
                    null))
        .isInstanceOf(AccountSubscriptionIntentRepository.FenceRejectedException.class)
        .hasMessage(
            "Ordinary lifecycle cannot replace the retained unpaid first-invoice cancellation");
    assertThat(f.transport().reads).isEqualTo(providerReads);
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), expectedRowVersion, f.providerId())
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    if (!noSendWitness) {
      var retainedUnpaidEvidence =
          one(
              c,
              "SELECT cancellation_request_id, invoice_id, payment_intent_id "
                  + "FROM subscription_first_invoice_unclaimed_unpaid_evidence "
                  + "WHERE cancellation_request_id = ?",
              cancellationId);
      assertThat(retainedUnpaidEvidence.get("cancellation_request_id", UUID.class))
          .isEqualTo(cancellationId);
      assertThat(retainedUnpaidEvidence.get("invoice_id", String.class))
          .isEqualTo(checkout.invoice().invoiceId());
      assertThat(retainedUnpaidEvidence.get("payment_intent_id", String.class))
          .isEqualTo(checkout.invoice().paymentIntentId());
    }
    assertThat(f.transport().reads).isEqualTo(providerReads);
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);

    if (!noSendWitness) checkout.advanceToLaterProviderSecond(confirmationRequestId);
    checkout.status("succeeded");
    if (!noSendWitness) {
      var delayed = checkout.syntheticSignedSuccess();
      var delayedEvent = checkout.verifier().verify(delayed.payload(), delayed.signature());
      in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(delayedEvent));
      var staleObservation = checkout.provider().observe(checkout.invoice());
      // Freeze the application read and let PostgreSQL cross its exact observation deadline.
      // Keep the preceding cancellation and consent on their original monotonic clock.
      var observationDeadline = staleObservation.readStartedAt().plusSeconds(20);
      one(
          c,
          "SELECT pg_sleep(GREATEST(0, EXTRACT(EPOCH FROM (?::timestamptz - clock_timestamp()))))",
          observationDeadline.atOffset(ZoneOffset.UTC));
      assertSqlState(
          "23514",
          "Late first-invoice payment observation expired before conflict insertion",
          () ->
              in(c, () -> checkout.payments().retainSignedOutcome(delayedEvent, staleObservation)));
      assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isZero();
    }

    Instant latePaymentBoundary = checkout.invoice().expiresAt().plusSeconds(1);
    c.tx()
        .executeWithoutResult(ignored -> {
          c.dsl().execute("SET LOCAL statement_timeout = '45s'");
          c.dsl()
              .fetchOne(
                  "SELECT pg_sleep(GREATEST(0, EXTRACT(EPOCH FROM (?::timestamptz - clock_timestamp()))))",
                  latePaymentBoundary.atOffset(ZoneOffset.UTC));
        });
    Instant databaseAfterExpiry =
        one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
    assertThat(databaseAfterExpiry).isAfter(checkout.invoice().expiresAt());
    f.clock().advanceToAtLeast(databaseAfterExpiry);
    var delivery = checkout.syntheticSignedSuccess();
    var signed =
        checkout.signWebhookPayload(delivery.payload().replace("evt_", "evt_late_success_"));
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
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(verified));
    var equivalent = checkout.signWebhookPayload(" \n" + signed.payload() + "\n ");
    var conflict = owner.completeSigned(equivalent.payload(), equivalent.signature());
    assertThat(conflict.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(conflict.requestId()).isEqualTo(confirmationRequestId);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isOne();
    assertThat(
            c.setup()
                .fetchSingle(
                    "SELECT cancellation_request_id FROM subscription_first_invoice_late_paid_conflicts")
                .get(0, UUID.class))
        .isEqualTo(cancellationId);
    assertThat(
            in(
                c,
                () ->
                    checkout
                        .payments()
                        .hasRetainedLatePaidConflict(checkout.invoice(), confirmationRequestId)))
        .isTrue();
    assertThat(
            in(
                c,
                () ->
                    checkout
                        .payments()
                        .hasRetainedLatePaidConflict(checkout.invoice(), UUID.randomUUID())))
        .isFalse();
    var paidObservation = checkout.provider().observe(checkout.invoice());
    assertThatThrownBy(
            () -> in(c, () -> checkout.payments().retainSignedSuccess(verified, paidObservation)))
        .isInstanceOf(IllegalStateException.class);
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "INSERT INTO subscription_first_invoice_success_evidence "
                        + "(request_id, subscription_id, provider_event_id, event_payload_digest, "
                        + "tuple_digest, observed_at) VALUES (?, ?, ?, ?, ?, ?::timestamptz)",
                    confirmationRequestId,
                    checkout.invoice().subscriptionId(),
                    verified.providerEventId(),
                    verified.payloadSha256(),
                    checkout.invoice().digest(),
                    java.time.OffsetDateTime.ofInstant(f.clock().instant(), ZoneOffset.UTC)));
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);

    String conflictQuery =
        "SELECT to_jsonb(conflict)::text || ':' || conflict.xmin::text "
            + "FROM subscription_first_invoice_late_paid_conflicts conflict WHERE subscription_id = ?";
    var retainedConflict =
        one(c, conflictQuery, checkout.invoice().subscriptionId()).get(0, String.class);
    var expiredLink =
        checkout.signWebhookPayload(signed.payload().replace("evt_", "evt_expired_link_"));
    var expiredEvent = checkout.verifier().verify(expiredLink.payload(), expiredLink.signature());
    in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(expiredEvent));
    var expiringObservation = checkout.provider().observe(checkout.invoice());
    Instant beforeLinkExpiry = f.clock().instant();
    f.clock().advanceToAtLeast(expiringObservation.readStartedAt().plusSeconds(20));
    try {
      assertThatThrownBy(() ->
              in(
                  c,
                  () -> checkout.payments().retainSignedOutcome(expiredEvent, expiringObservation)))
          .isInstanceOf(
              AccountHostingFirstInvoicePaymentRepository.LatePaidReplayObservationUnavailable
                  .class);
    } finally {
      f.clock().advance(Duration.between(f.clock().instant(), beforeLinkExpiry));
    }
    assertThat(count(c, "subscription_first_invoice_late_paid_event_replays")).isZero();
    assertThat(one(c, conflictQuery, checkout.invoice().subscriptionId()).get(0, String.class))
        .isEqualTo(retainedConflict);

    var distinctSuccess =
        checkout.signWebhookPayload(signed.payload().replace("evt_", "evt_second_success_"));
    var linked = checkout.verifier().verify(distinctSuccess.payload(), distinctSuccess.signature());
    assertThat(owner.completeSigned(distinctSuccess.payload(), distinctSuccess.signature()))
        .isEqualTo(conflict);
    assertThat(one(c, conflictQuery, checkout.invoice().subscriptionId()).get(0, String.class))
        .isEqualTo(retainedConflict);
    var replayLink =
        one(
            c,
            "SELECT subscription_id, event_payload_digest "
                + "FROM subscription_first_invoice_late_paid_event_replays WHERE provider_event_id = ?",
            linked.providerEventId());
    assertThat(replayLink.get("subscription_id", UUID.class))
        .isEqualTo(checkout.invoice().subscriptionId());
    assertThat(replayLink.get("event_payload_digest", String.class))
        .isEqualTo(linked.payloadSha256());
    assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isOne();
    assertThat(
            c.setup()
                .fetchSingle(
                    "SELECT provider_event_id FROM subscription_first_invoice_late_paid_conflicts")
                .get(0, String.class))
        .isEqualTo(verified.providerEventId());
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);

    var consent =
        c.setup()
            .fetchSingle(
                "SELECT consented_at FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                confirmationRequestId)
            .get(0, java.time.OffsetDateTime.class);
    var earlyReplay =
        checkout.signWebhookPayload(
            signed
                .payload()
                .replace("evt_", "evt_early_replay_")
                .replace(
                    "\"created\":" + verified.eventCreatedAtEpochSeconds() + ",",
                    "\"created\":" + (consent.toEpochSecond() - 1) + ","));
    var early = checkout.verifier().verify(earlyReplay.payload(), earlyReplay.signature());
    assertThat(early.eventCreatedAtEpochSeconds()).isLessThan(consent.toEpochSecond());
    in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(early));
    assertSqlState(
        "23514",
        () ->
            c.setup()
                .execute(
                    "INSERT INTO subscription_first_invoice_late_paid_event_replays "
                        + "(provider_event_id, subscription_id, event_payload_digest) VALUES (?, ?, ?)",
                    early.providerEventId(),
                    checkout.invoice().subscriptionId(),
                    early.payloadSha256()));
    assertThat(count(c, "subscription_first_invoice_late_paid_event_replays")).isOne();

    if (!noSendWitness) {
      var normalTime = f.clock().instant();
      var beforeConsent = consent.toInstant().minusMillis(1);
      String sameSecondPayload =
          signed
              .payload()
              .replace("evt_", "evt_same_second_early_receipt_")
              .replace(
                  "\"created\":" + verified.eventCreatedAtEpochSeconds() + ",",
                  "\"created\":" + consent.toEpochSecond() + ",");
      StripeHostingWebhookVerifier.VerifiedEvent firstDelivery;
      // Authenticate the delivery at its original controlled receipt time.
      f.clock().advance(Duration.between(normalTime, beforeConsent));
      try {
        var sameSecond = checkout.signWebhookPayload(sameSecondPayload);
        firstDelivery = checkout.verifier().verify(sameSecond.payload(), sameSecond.signature());
        in(c, () -> new StripeEventInboxRepository(c.dsl()).retainOrReplay(firstDelivery));
      } finally {
        f.clock().advanceToAtLeast(normalTime);
      }
      assertThat(firstDelivery.eventCreatedAtEpochSeconds()).isEqualTo(consent.toEpochSecond());
      assertThat(
              one(
                      c,
                      "SELECT received_at FROM stripe_event_inbox WHERE provider_event_id = ?",
                      firstDelivery.providerEventId())
                  .get(0, OffsetDateTime.class)
                  .toInstant())
          .isEqualTo(beforeConsent)
          .isBefore(consent.toInstant());
      assertSqlState(
          "23514",
          "Late first-invoice payment does not prove original consent preceded it",
          () ->
              c.setup()
                  .execute(
                      "INSERT INTO subscription_first_invoice_late_paid_event_replays "
                          + "(provider_event_id, subscription_id, event_payload_digest) VALUES (?, ?, ?)",
                      firstDelivery.providerEventId(),
                      checkout.invoice().subscriptionId(),
                      firstDelivery.payloadSha256()));
      assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isOne();
      assertThat(count(c, "subscription_first_invoice_late_paid_event_replays")).isOne();
      assertThat(count(c, "subscription_first_invoice_late_paid_conflict_events")).isZero();
    }

    checkout.status("requires_confirmation");
    int providerReadsBeforeReplay = checkout.providerReads();
    assertThat(owner.completeSigned(distinctSuccess.payload(), distinctSuccess.signature()))
        .isEqualTo(conflict);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflict_events")).isZero();
    assertThat(owner.completeSigned(signed.payload(), signed.signature())).isEqualTo(conflict);
    assertThat(owner.completeSigned(equivalent.payload(), equivalent.signature()))
        .isEqualTo(conflict);
    assertThat(checkout.providerReads()).isEqualTo(providerReadsBeforeReplay);
    assertThat(
            c.setup()
                .fetchSingle(
                    "SELECT event_payload_digest FROM subscription_first_invoice_late_paid_conflicts")
                .get(0, String.class))
        .isEqualTo(verified.payloadSha256());
    var unrelated =
        checkout.signWebhookPayload(
            signed
                .payload()
                .replace("evt_", "evt_unrelated_")
                .replace("payment_intent.succeeded", "invoice.paid"));
    assertThat(owner.completeSigned(unrelated.payload(), unrelated.signature()).state())
        .isEqualTo("IGNORED");
    checkout.status("succeeded");
    int providerReadsBeforeWrongMethod = checkout.providerReads();
    var wrongMethod =
        checkout.signWebhookPayload(
            signed
                .payload()
                .replace("evt_", "evt_wrongmethod_")
                .replace(checkout.invoice().providerPaymentMethodId(), "pm_other"));
    assertThatThrownBy(() -> owner.completeSigned(wrongMethod.payload(), wrongMethod.signature()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(checkout.providerReads()).isEqualTo(providerReadsBeforeWrongMethod);
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isOne();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(f.service().readCurrent(f.creation().tenantId()).gameplayAvailable()).isFalse();
  }

  @Test
  void signedPaymentAfterCancellationBeforeConsentRetainsOperatorConflict() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        checkout.invoice().subscriptionId(), checkout.invoice().ownerAccountId()));
    f.transport().json = response(f, "canceled");
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.COMMITTED);
    List<String> canceledImage = firstInvoiceImage(c);
    f.clock()
        .advanceToAtLeast(
            one(c, "SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant());
    checkout.status("succeeded");
    var signed = checkout.syntheticSignedSuccessAt(checkout.invoice().capturedAt().minusSeconds(1));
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

    var conflict = owner.completeSigned(signed.payload(), signed.signature());
    assertThat(conflict.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(conflict.requestId()).isEqualTo(cancellationId);
    var retained =
        c.setup()
            .fetchSingle(
                "SELECT request_id, lifecycle_request_id, cancellation_request_id FROM subscription_first_invoice_late_paid_conflicts");
    assertThat(retained.get("request_id")).isNull();
    assertThat(retained.get("lifecycle_request_id")).isNull();
    assertThat(retained.get("cancellation_request_id", UUID.class)).isEqualTo(cancellationId);
    assertThat(
            in(c, () -> checkout.payments().hasRetainedLatePaidConflict(checkout.invoice(), null)))
        .isTrue();
    var secondEvent =
        checkout.signWebhookPayload(signed.payload().replace("evt_", "evt_distinct_"));
    checkout.status("requires_confirmation");
    int providerReadsBeforeDistinctEvent = checkout.providerReads();
    assertThat(owner.completeSigned(secondEvent.payload(), secondEvent.signature()).state())
        .isEqualTo("RECONCILING");
    assertThat(checkout.providerReads()).isGreaterThan(providerReadsBeforeDistinctEvent);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflict_events")).isZero();
    checkout.status("succeeded");
    assertThat(owner.completeSigned(secondEvent.payload(), secondEvent.signature()))
        .isEqualTo(conflict);
    checkout.status("requires_confirmation");
    int providerReadsBeforeExactReplay = checkout.providerReads();
    assertThat(owner.completeSigned(signed.payload(), signed.signature())).isEqualTo(conflict);
    assertThat(owner.completeSigned(secondEvent.payload(), secondEvent.signature()))
        .isEqualTo(conflict);
    assertThat(checkout.providerReads()).isEqualTo(providerReadsBeforeExactReplay);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflict_events")).isOne();
    assertThat(firstInvoiceImage(c)).isEqualTo(canceledImage);
    assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isOne();
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void committedSignedIntakePreventsRacingConsent() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    // Keep the receipt on the same clock as capture before testing the independent consent race.
    f.clock().advanceToAtLeast(checkout.invoice().capturedAt());
    advanceWithDatabaseTime(c, f.clock(), Duration.ZERO);
    var signed = checkout.syntheticSignedSuccessAt(checkout.invoice().capturedAt());
    checkout.status("succeeded");
    var verifier = checkout.verifier();
    var verified = verifier.verify(signed.payload(), signed.signature());
    var payments = org.mockito.Mockito.spy(checkout.payments());
    var injected = new java.util.concurrent.atomic.AtomicBoolean();
    try (var executor = Executors.newSingleThreadExecutor()) {
      org.mockito.Mockito.doAnswer(
              invocation -> {
                var classification =
                    (AccountHostingFirstInvoicePaymentRepository.SignedClassification)
                        invocation.callRealMethod();
                if (injected.compareAndSet(false, true)) {
                  assertThat(classification.candidate()).isNull();
                  assertThat(classification.reconciliationOnly()).isTrue();
                  // Signed intake is already durable when this independent consent attempt starts.
                  assertThatThrownBy(() ->
                          executor
                              .submit(() ->
                                  checkout.prepareConfirmationDispatch(
                                      CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD))
                              .get(20, TimeUnit.SECONDS))
                      .isInstanceOf(java.util.concurrent.ExecutionException.class)
                      .hasCauseInstanceOf(
                          AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained
                              .class);
                }
                return classification;
              })
          .when(payments)
          .classifySignedEvent(org.mockito.ArgumentMatchers.any());
      var owner =
          new net.firedevops.firemud.accountservice.service.session
              .AccountHostingFirstInvoicePaymentService(
              mock(
                  net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                      .class),
              mock(
                  net.firedevops.firemud.accountservice.service.session
                      .AccountRecentReauthenticationService.class),
              payments,
              new StripeEventInboxRepository(c.dsl()),
              checkout.provider(),
              verifier,
              f.service(),
              new DataSourceTransactionManager(c.source()));
      assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
          .isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    }
    assertThat(injected).isTrue();
    assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
    assertThat(count(c, "subscription_first_invoice_unconsented_paid_events")).isOne();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    // Concurrent consent cannot turn the earlier provider event into paid proof.
    var classification = in(c, () -> checkout.payments().classifySignedEvent(verified));
    assertThat(classification.candidate()).isNull();
    assertThat(classification.reconciliationOnly()).isTrue();
    assertThat(count(c, "stripe_event_inbox")).isOne();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void signedIntakeRetainedAfterReauthenticationPreventsConsent() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    f.clock().advanceToAtLeast(checkout.invoice().capturedAt());
    advanceWithDatabaseTime(c, f.clock(), Duration.ZERO);
    var signed = checkout.syntheticSignedSuccessAt(checkout.invoice().capturedAt());
    var verified = checkout.verifier().verify(signed.payload(), signed.signature());
    var inbox = new StripeEventInboxRepository(c.dsl());

    assertThatThrownBy(() ->
            checkout.prepareConfirmationDispatch(
                CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD,
                () -> in(c, () -> inbox.retainOrReplay(verified))))
        .isInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained.class);
    assertThat(count(c, "stripe_event_inbox")).isOne();
    assertThat(count(c, "account_recent_reauthentication_consumptions")).isZero();
    assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
    assertThat(count(c, "subscription_first_invoice_authorizations")).isZero();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void signedPaymentBeforeCancellationWithoutConsentRetainsOperatorObligation() throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout = prepareFirstInvoice(f);
    UUID cancellationId = UUID.randomUUID();
    long version =
        in(
            c,
            () ->
                checkout
                    .payments()
                    .ownerRowVersion(
                        checkout.invoice().subscriptionId(), checkout.invoice().ownerAccountId()));
    checkout.status("succeeded");
    // The provider's clock can lag local capture; first authenticated intake is still later.
    var signed = checkout.syntheticSignedSuccessAt(checkout.invoice().capturedAt().minusSeconds(1));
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

    assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
        .isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    f.transport().json = response(f, "canceled");
    assertThat(
            f.service()
                .reconcileUnpaidFirstInvoiceCancellation(
                    cancellationId, f.creation().requestId(), version, f.providerId())
                .outcome())
        .isEqualTo(Outcome.RECONCILING);
    assertThat(owner.completeSigned(signed.payload(), signed.signature()).state())
        .isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(count(c, "subscription_first_invoice_late_paid_conflicts")).isZero();
    assertThat(count(c, "subscription_first_invoice_unconsented_paid_events")).isOne();
    assertThat(owner.completeSigned(signed.payload(), signed.signature()).requestId())
        .isEqualTo(f.creation().requestId());
    assertThatThrownBy(() ->
            c.setup().execute("DELETE FROM subscription_first_invoice_unconsented_paid_events"))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> c.setup().execute("TRUNCATE subscription_first_invoice_unconsented_paid_events"))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() ->
            c.setup()
                .execute(
                    "UPDATE subscription_first_invoice_unconsented_paid_events SET event_payload_digest = 'sha256:' || repeat('0', 64)"))
        .isInstanceOf(RuntimeException.class);
    var second = checkout.signWebhookPayload(signed.payload().replace("evt_", "evt_distinct_"));
    assertThat(owner.completeSigned(second.payload(), second.signature()).requestId())
        .isEqualTo(f.creation().requestId());
    assertThat(count(c, "subscription_first_invoice_unconsented_paid_events")).isEqualTo(2);
    checkout.status("requires_confirmation");
    int providerReadsBeforeExactReplay = checkout.providerReads();
    assertThat(owner.completeSigned(signed.payload(), signed.signature()).requestId())
        .isEqualTo(f.creation().requestId());
    assertThat(checkout.providerReads()).isEqualTo(providerReadsBeforeExactReplay);
    assertThatThrownBy(() ->
            checkout.prepareConfirmationDispatch(
                CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD))
        .isInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained.class);
    assertThat(count(c, "subscription_first_invoice_confirmations")).isZero();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
    assertThat(count(c, "subscription_first_invoice_completions")).isZero();
    assertThat(checkout.confirmations()).isZero();
  }

  @Test
  void unavailableReservedInstrumentRefusesFirstInvoiceCommandWithoutClaimOrProviderPost()
      throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var dispatch =
        checkout.prepareConfirmationDispatch(
            CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    var instrument = f.instrument();
    in(
        c,
        () ->
            new AccountPaymentInstrumentRepository(c.dsl())
                .recordAvailability(
                    new AccountPaymentInstrumentRepository.AvailabilityObservation(
                        UUID.randomUUID(),
                        instrument.instrumentUuid(),
                        instrument.accountUuid(),
                        instrument.rowVersion(),
                        AccountPaymentInstrumentRecord.State.UNAVAILABLE,
                        instrument.display(),
                        "sha256:" + "e".repeat(64))));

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
                                        checkout.invoice().ownerAccountId(),
                                        checkout.provider().confirmationTransportBudget(),
                                        dispatch.validUntil().plusSeconds(60))),
                    claim -> {
                      throw new AssertionError(
                          "Unavailable instrument must not authorize dispatch");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(checkout.confirmations()).isZero();
    assertThat(count(c, "subscription_first_invoice_command_claims")).isZero();
  }

  @ParameterizedTest
  @CsvSource({
    "false, true, false",
    "true, true, false",
    "false, false, false",
    "false, true, true"
  })
  void paidFirstInvoiceWithCanceledProviderKeepsCustodyAndRecordsOperatorWork(
      boolean effectiveCancellation, boolean commandClaimed, boolean exhaustReadBudget)
      throws Exception {
    Context c = context("latest");
    Fixture f = fixture(c);
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            c.source(),
            c.dsl(),
            c.tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            f.owner());
    var paid =
        commandClaimed
            ? checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD)
            : checkout.prepareConfirmationDispatch(
                CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    if (!commandClaimed) {
      checkout.advanceToLaterProviderSecond(paid.requestId());
      checkout.status("succeeded");
    }
    int expectedClaims = commandClaimed ? 1 : 0;
    assertThat(count(c, "subscription_first_invoice_command_claims")).isEqualTo(expectedClaims);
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
    if (exhaustReadBudget) f.transport().failure = mock(StripeException.class);
    var signed = checkout.signedSuccess();
    var result = owner.completeSigned(signed.payload(), signed.signature());
    if (exhaustReadBudget) {
      assertThat(result.state()).isEqualTo("RECONCILING");
      f.clock().advance(Duration.ofSeconds(2));
      var retry = checkout.signedSuccess();
      assertThat(owner.completeSigned(retry.payload(), retry.signature()).state())
          .isEqualTo("RECONCILING");
    } else if (effectiveCancellation) {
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

    f.clock().advance(Duration.ofSeconds(exhaustReadBudget ? 2 : 1));
    var redelivery = checkout.signedSuccess();
    assertThat(redelivery.payload()).isEqualTo(signed.payload());
    var confirmed = owner.completeSigned(redelivery.payload(), redelivery.signature());
    assertThat(confirmed.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(confirmed.requestId()).isEqualTo(paid.requestId());
    String retainedReason =
        exhaustReadBudget ? "ATTEMPT_OR_STALL_BUDGET" : "PAID_FIRST_INVOICE_PROVIDER_CANCELED";
    assertThat(confirmed.reason()).isEqualTo(retainedReason);
    assertThat(owner.completeSigned(redelivery.payload(), redelivery.signature()))
        .isEqualTo(confirmed);
    assertThat(checkout.confirmations()).isEqualTo(expectedClaims);
    assertThat(count(c, "subscription_lifecycle_operator_outbox")).isOne();
    assertThat(
            one(
                    c,
                    "SELECT reason FROM subscription_lifecycle_operator_outbox WHERE request_id = ?",
                    paid.lifecycleRequestId())
                .get("reason", String.class))
        .isEqualTo(retainedReason);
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
    assertThat(count(c, "subscription_first_invoice_unclaimed_unpaid_evidence")).isZero();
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
    f.transport().failure = null;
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
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    f.creation().requestId())
                .get(0, String.class))
        .isEqualTo("CANCELED");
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
    int providerReadsBeforeReplay = checkout.providerReads();
    var stableReplay = owner.completeSigned(redelivery.payload(), redelivery.signature());
    assertThat(f.transport().reads).isEqualTo(readsBeforeReplay);
    assertThat(checkout.providerReads()).isEqualTo(providerReadsBeforeReplay);
    assertThat(stableReplay.state()).isEqualTo("CANCELED");
    assertThat(stableReplay.requestId()).isEqualTo(paid.requestId());
    var successor = replaceCanceledSubscription(f, request);
    assertThat(successor.subscriptionId()).isNotEqualTo(paid.invoice().subscriptionId());
    int readsAfterReplacement = f.transport().reads;
    int providerReadsAfterReplacement = checkout.providerReads();
    assertThat(owner.completeSigned(redelivery.payload(), redelivery.signature()))
        .isEqualTo(stableReplay);
    assertThat(f.transport().reads).isEqualTo(readsAfterReplacement);
    assertThat(checkout.providerReads()).isEqualTo(providerReadsAfterReplacement);
    assertThat(count(c, "subscription_first_invoice_success_evidence")).isOne();
    assertThat(checkout.confirmations()).isEqualTo(expectedClaims);
  }

  @Test
  void freshReadsBeyondObservationAgePreserveCommittedReceiptAndAuthorityUntilRealPeriodEnd() {
    for (String status : List.of("active", "trialing")) {
      Context c = context("latest");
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
      Context c = context("latest");
      Fixture f = fixture(c);
      long expectedSequence;
      if (providerCanceled) {
        f.transport().json = response(f, "canceled");
        commitInitialProviderCancellation(f);
        expectedSequence = 1L;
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
        expectedSequence = 3L;
      }
      String canceledFacts = f.transport().json;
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
        assertThat(canceled.tenantBillingSequence()).isEqualTo(expectedSequence);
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
      f.transport().json = canceledFacts;
      assertThat(f.service().readCurrent(f.creation().tenantId()).gameplayAvailable()).isFalse();
      assertThat(c.setup().fetch(receiptRows).intoMaps()).isEqualTo(receipts);
      assertThat(one(c, authorityRow, f.creation().tenantId())).isEqualTo(authority);
      assertThat(count(c, "account_tenant_entitlement_outbox_events")).isEqualTo(expectedSequence);
      assertThat(count(c, "account_authority_outbox_events")).isEqualTo(expectedSequence);
      assertThat(count(c, "subscription_lifecycle_receipts")).isEqualTo(expectedSequence);
      assertThat(count(c, "subscription_provider_terminal_resolutions"))
          .isEqualTo(providerCanceled ? 1 : 0);
    }
  }

  @Test
  void inFlightAndStaleObservationOrChangedSdkFactsNeverRefreshAnOldPositiveSnapshot() {
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
    Context c = context("latest");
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
        })
        .anySatisfy(row -> {
          assertThat(row.get("version")).isEqualTo("1043");
          assertThat(row.get("script"))
              .isEqualTo("V1043__hosting_first_invoice_operation_fence.sql");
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

  private AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch paidClaim(Fixture f) {
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            invoiceCheckoutDirectory,
            f.context().source(),
            f.context().dsl(),
            f.context().tx(),
            f.creation(),
            f.instrument(),
            f.providerId(),
            f.clock(),
            owner(f.context(), f.clock(), f.context().intents(), Duration.ofMinutes(1)));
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

  private static AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim dispatchedClaim(
      Fixture f) {
    var claim = claim(f);
    var prepared =
        in(f.context(), () -> f.owner().prepareProviderDispatch(claim, UUID.randomUUID()));
    var dispatch = in(f.context(), () -> f.owner().readProviderDispatch(prepared));
    assertThat(dispatch.initialCallAllowed()).isTrue();
    return dispatch.claim();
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
    Context c = context("latest");
    Fixture f = fixture(c);
    var claim = dispatchedClaim(f);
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

  private static String firstInvoiceCompletionImage(Context c) {
    return one(
            c,
            "SELECT to_jsonb(completion)::text || ':' || completion.xmin::text "
                + "FROM subscription_first_invoice_completions completion")
        .get(0, String.class);
  }

  private static void assertCompletionRemainsImmutable(
      Context c, List<String> before, String completionBefore) {
    for (String sql :
        List.of(
            "DELETE FROM subscription",
            "DELETE FROM subscription_first_invoice_completions",
            "UPDATE subscription_first_invoice_completions SET committed_at = committed_at",
            "TRUNCATE subscription_first_invoice_completions")) {
      assertThatThrownBy(() -> c.setup().execute(sql))
          .isInstanceOf(org.jooq.exception.DataAccessException.class);
      assertThat(firstInvoiceImage(c)).isEqualTo(before);
      assertThat(firstInvoiceCompletionImage(c)).isEqualTo(completionBefore);
    }
  }

  /** Controlled authorization callback only; no genuine actor/primary-authentication claim. */
  private record FailedResolution(
      Fixture fixture, Request request, String failureImage, long auditRowsBefore) {}

  private void activate(Fixture f) {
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

  private static TransitionResult commitInitialProviderCancellation(Fixture f) {
    var lifecycle = owner(f.context(), f.clock(), f.context().intents(), Duration.ofMinutes(1));
    var initial =
        Objects.requireNonNull(
            in(f.context(), () -> lifecycle.claim(f.creation().requestId(), 1, UUID.randomUUID()))
                .claim());
    var prepared =
        in(f.context(), () -> lifecycle.prepareProviderDispatch(initial, UUID.randomUUID()));
    var dispatch = in(f.context(), () -> lifecycle.readProviderDispatch(prepared));
    assertThat(dispatch.initialCallAllowed()).isTrue();
    var claim = dispatch.claim();
    var result =
        f.service()
            .reconcile(
                UUID.randomUUID(),
                f.creation().requestId(),
                claim.subscriptionRowVersion(),
                f.providerId(),
                claim.attemptId());
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    int reads = f.transport().reads;
    var replay =
        in(f.context(), () -> f.owner().resumeProvisioningCancellation(claim, result.requestId()));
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
    var terminalInvoiceTransport =
        new ControlledFirstInvoiceTransport(creation, instrument, "sub_" + row, true);
    var terminalInvoiceClient =
        new net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient(
            new com.stripe.StripeClient(terminalInvoiceTransport),
            clock,
            Duration.ofMillis(250),
            Duration.ofSeconds(1));
    var service =
        new AccountHostingSubscriptionLifecycleService(
            repository,
            observer,
            new DataSourceTransactionManager(c.source()),
            terminalInvoiceClient);
    Fixture fixture =
        new Fixture(
            c,
            creation,
            instrument,
            "sub_" + row,
            clock,
            transport,
            terminalInvoiceTransport,
            repository,
            observer,
            service);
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

  private static String naturalExpiryResponse(
      Fixture f, AccountHostingFirstInvoicePayment invoice) {
    return response(f, "incomplete_expired")
        .replace(
            "\"current_period_start\":" + f.creation().createdAt().getEpochSecond(),
            "\"current_period_start\":null")
        .replace(
            "\"current_period_end\":" + (f.creation().createdAt().getEpochSecond() + 3600),
            "\"current_period_end\":null")
        .replace(
            "\"cancel_at_period_end\":false",
            "\"latest_invoice\":\""
                + invoice.invoiceId()
                + "\",\"created\":"
                + invoice.expiresAt().minus(Duration.ofHours(23)).getEpochSecond()
                + ",\"cancel_at_period_end\":false");
  }

  // Runtime fixtures use the latest schema; upgrade witnesses pin their historical targets.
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
      ControlledFirstInvoiceTransport terminalInvoiceTransport,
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
