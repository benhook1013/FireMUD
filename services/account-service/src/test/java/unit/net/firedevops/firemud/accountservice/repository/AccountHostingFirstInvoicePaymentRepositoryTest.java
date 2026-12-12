package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ExpectedBinding;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.OperationType;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.client.StripeVerifiedPaymentIntent;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimBearerBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreateRequest.OwnerFence;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationPolicy;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountHostingFirstInvoicePaymentRepositoryTest {
  private static final Duration COMMAND_BUDGET = Duration.ofSeconds(2);
  private static final Instant TEST_BEARER_EXPIRY = RenewalFixture.NOW.plusSeconds(240);
  private final DSLContext dsl = mock(DSLContext.class);
  private final AccountHostingFirstInvoicePaymentRepository payments =
      new AccountHostingFirstInvoicePaymentRepository(
          dsl, mock(AccountSubscriptionIntentRepository.class), Clock.systemUTC());

  @AfterEach
  void clearTransactions() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
  }

  @Test
  void ownerReadRecoversOnlyTheExactPreRowIdentityEvenAfterExpiryWithoutMutation() {
    var f = new OwnerReferenceFixture();
    assertThat(f.read()).isEqualTo(f.original);
    verify(f.repository).requireOwner(f.invoice.subscriptionId(), f.invoice.ownerAccountId());
    verify(f.repository).requireAwaitingPayment(f.invoice, 3);
    verify(f.dsl)
        .fetchOne(
            "SELECT * FROM subscription_first_invoice_operation_fences WHERE subscription_id = ?"
                + " FOR UPDATE",
            f.invoice.subscriptionId());
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
    f.fencePresent = false;
    assertThat(f.read()).isNull();

    f.fencePresent = true;
    f.confirmation = UUID.randomUUID();
    assertThat(f.read()).isNull();
  }

  @Test
  void inconsistentExistingFenceCannotLookLikeAnAbsentOriginalOperation() {
    for (var mismatch :
        Map.<String, Object>of(
                "subscription_id", UUID.randomUUID(),
                "account_uuid", UUID.randomUUID(),
                "tuple_digest", "sha256:" + "c".repeat(64),
                "expected_row_version", 4L,
                "invoice_expires_at", Instant.EPOCH.atOffset(java.time.ZoneOffset.UTC))
            .entrySet()) {
      var f = new OwnerReferenceFixture();
      f.fields.put(mismatch.getKey(), mismatch.getValue());
      assertThatThrownBy(f::read).isInstanceOf(IllegalStateException.class);
    }
    var missingIdentity = new OwnerReferenceFixture();
    missingIdentity.fields.remove("request_id");
    assertThatThrownBy(missingIdentity::read).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void preRowReferenceRefusesAuthorizationDispatchOrCommandWithoutAConfirmation() {
    var f = new OwnerReferenceFixture();
    f.version = 1;
    assertThatThrownBy(f::read).isInstanceOf(IllegalStateException.class);
    f.version = 0;
    f.dispatched = true;
    assertThatThrownBy(f::read).isInstanceOf(IllegalStateException.class);
    f.dispatched = false;
    f.commandClaimed = true;
    assertThatThrownBy(f::read).isInstanceOf(IllegalStateException.class);
    f.fencePresent = false;
    assertThatThrownBy(f::read).isInstanceOf(IllegalStateException.class);
  }

  private static final class OwnerReferenceFixture {
    final DSLContext dsl = mock(DSLContext.class);
    final AccountHostingFirstInvoicePayment invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    final UUID original = UUID.randomUUID();
    final Map<String, Object> fields = new HashMap<>();
    final AccountHostingFirstInvoicePaymentRepository repository;
    UUID confirmation;
    long version;
    boolean fencePresent = true;
    boolean dispatched;
    boolean commandClaimed;

    OwnerReferenceFixture() {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      repository =
          spy(
              new AccountHostingFirstInvoicePaymentRepository(
                  dsl,
                  mock(AccountSubscriptionIntentRepository.class),
                  Clock.fixed(invoice.expiresAt().plusSeconds(1), java.time.ZoneOffset.UTC)));
      doReturn(invoice)
          .when(repository)
          .requireOwner(invoice.subscriptionId(), invoice.ownerAccountId());
      doReturn(3L)
          .when(repository)
          .ownerRowVersion(invoice.subscriptionId(), invoice.ownerAccountId());
      doAnswer(call -> confirmation)
          .when(repository)
          .confirmationRequestId(invoice.subscriptionId());
      doAnswer(call -> version).when(repository).authorizationVersion(invoice.subscriptionId());
      doNothing().when(repository).requireAwaitingPayment(invoice, 3);
      fields.put("subscription_id", invoice.subscriptionId());
      fields.put("request_id", original);
      fields.put("account_uuid", invoice.ownerAccountId());
      fields.put("tuple_digest", invoice.digest());
      fields.put("expected_row_version", 3L);
      fields.put("invoice_expires_at", invoice.expiresAt().atOffset(java.time.ZoneOffset.UTC));
      Record fence = row(fields);
      when(dsl.fetchOne(anyString(), any(Object[].class)))
          .thenAnswer(call -> {
            String sql = call.getArgument(0);
            if (sql.contains("operation_fences")) return fencePresent ? fence : null;
            if (sql.contains("first_invoice_dispatches")) return dispatched ? fence : null;
            if (sql.contains("first_invoice_command_claims")) return commandClaimed ? fence : null;
            throw new AssertionError(sql);
          });
    }

    UUID read() {
      return repository.preRowOriginalRequestId(invoice.subscriptionId(), invoice.ownerAccountId());
    }
  }

  @Test
  void immutableDigestBindsExistingProviderInvoiceIntentInstrumentPolicyAndExpiry() {
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    assertThat(invoice.digest()).isEqualTo(invoice("in_exact", "pi_exact", 2400, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_other", "pi_exact", 2400, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_exact", "pi_other", 2400, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_exact", "pi_exact", 2500, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_exact", "pi_exact", 2400, "eur").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    UUID.randomUUID(),
                    invoice.billingPolicyDigest(),
                    invoice.expiresAt())
                .digest())
        .isNotEqualTo(
            invoice(
                    invoice.invoiceId(),
                    invoice.paymentIntentId(),
                    invoice.amount(),
                    invoice.currency(),
                    invoice.paymentInstrumentId(),
                    invoice.billingPolicyDigest(),
                    invoice.capturedAt(),
                    invoice.expiresAt(),
                    "pm_other")
                .digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    invoice.paymentInstrumentId(),
                    "sha256:" + "c".repeat(64),
                    invoice.expiresAt())
                .digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    invoice.paymentInstrumentId(),
                    invoice.billingPolicyDigest(),
                    invoice.expiresAt().minusSeconds(1))
                .digest())
        .isNotEqualTo(
            invoice(
                    invoice.invoiceId(),
                    invoice.paymentIntentId(),
                    invoice.amount(),
                    invoice.currency(),
                    invoice.paymentInstrumentId(),
                    invoice.billingPolicyDigest(),
                    invoice.capturedAt(),
                    invoice.expiresAt(),
                    invoice.providerPaymentMethodId(),
                    invoice.billingPolicyVersion() + 1)
                .digest());
  }

  @Test
  void invoiceDigestUsesPostgresTimestampPrecision() {
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    var subMicrosecond =
        invoice(
            invoice.invoiceId(),
            invoice.paymentIntentId(),
            invoice.amount(),
            invoice.currency(),
            invoice.paymentInstrumentId(),
            invoice.billingPolicyDigest(),
            invoice.capturedAt().plusNanos(900),
            invoice.expiresAt().plusNanos(900));
    assertThat(subMicrosecond).isEqualTo(invoice);
    assertThat(subMicrosecond.digest()).isEqualTo(invoice.digest());
    assertThatThrownBy(() ->
            invoice(
                invoice.invoiceId(),
                invoice.paymentIntentId(),
                invoice.amount(),
                invoice.currency(),
                invoice.paymentInstrumentId(),
                invoice.billingPolicyDigest(),
                invoice.capturedAt(),
                invoice.capturedAt().plusNanos(900)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingAndReadonlyTransactionsCannotReadOrMutateCheckout() {
    for (boolean readOnly : new boolean[] {false, true}) {
      TransactionSynchronizationManager.setActualTransactionActive(readOnly);
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(readOnly);
      assertThatThrownBy(() -> payments.find(UUID.randomUUID()))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> payments.retainAwaitingPayment(null, null, null))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> payments.retainSignedSuccess(null, null))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> payments.readDispatch(null, null))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(dsl);
  }

  @ParameterizedTest
  @CsvSource({"pi_renewal", "pi_unrelated"})
  void signedIntentWithoutFirstInvoiceConfirmationHasNoCandidate(String intentId) {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var event = mock(VerifiedEvent.class);
    when(event.eventType()).thenReturn("payment_intent.succeeded");
    when(event.successfulPaymentIntent())
        .thenReturn(
            new StripeVerifiedPaymentIntent(
                intentId, null, null, null, null, null, null, null, null));

    var classification = payments.classifySignedEvent(event);
    assertThat(classification.candidate()).isNull();
    assertThat(classification.reconciliationOnly()).isFalse();
    assertThatThrownBy(() -> payments.retainSignedSuccess(event, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
  }

  @Test
  void verifiedNonSuccessEventHasNoFirstInvoiceCandidateAndCannotRetainSuccess() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var event = mock(VerifiedEvent.class);
    when(event.eventType()).thenReturn("invoice.paid");

    assertThat(payments.classifySignedEvent(event))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, false));
    assertThatThrownBy(() -> payments.retainSignedSuccess(event, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
  }

  @Test
  void signedSuccessLookupSelectsTheExactRetainedEventAndFirstInvoiceIntent() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    var repository = spy(payments);
    doReturn(invoice).when(repository).find(invoice.subscriptionId());
    UUID requestId = UUID.randomUUID();
    UUID providerId = UUID.randomUUID();
    UUID lifecycleId = UUID.randomUUID();
    UUID reauthenticationId = UUID.randomUUID();
    var providerSecond = OffsetDateTime.parse("2026-11-07T00:01:00Z");
    var receiptTimes =
        Map.of(
            "evt_019", providerSecond.plusNanos(200_000_000),
            "evt_027", providerSecond.plusSeconds(1).plusNanos(200_000_000),
            "evt_062", providerSecond.plusNanos(700_000_000),
            "evt_063", providerSecond.plusNanos(700_000_000),
            "evt_064", providerSecond.plusNanos(700_000_000));
    List<List<Object>> boundLookups = new ArrayList<>();
    when(dsl.fetchOne(anyString(), any(Object[].class)))
        .thenAnswer(call -> {
          String sql = call.getArgument(0);
          Object[] values = (Object[]) call.getRawArguments()[1];
          assertThat(sql).contains("intake.provider_event_id = ?", "i.payment_intent_id = ?");
          assertThat(values).hasSize(2);
          boundLookups.add(List.of(values[0], values[1]));
          var firstReceivedAt = receiptTimes.get(values[0]);
          if (!invoice.paymentIntentId().equals(values[1])) return null;
          var result = new HashMap<String, Object>();
          result.putAll(
              Map.of(
                  "request_id",
                  requestId,
                  "original_subscription_id",
                  invoice.subscriptionId(),
                  "expected_row_version",
                  3L,
                  "provider_idempotency_id",
                  providerId,
                  "lifecycle_request_id",
                  lifecycleId,
                  "reauthentication_evidence_id",
                  reauthenticationId,
                  "consented_at",
                  providerSecond.plusNanos(500_000_000),
                  "original_checkout_held",
                  true,
                  "valid_until",
                  OffsetDateTime.parse("2026-11-07T00:02:00Z")));
          result.put("original_captured_at", invoice.capturedAt().atOffset(ZoneOffset.UTC));
          result.put("first_received_at", firstReceivedAt);
          if ("evt_063".equals(values[0])) result.put("consented_at", null);
          return row(result);
        });

    assertThat(repository.classifySignedEvent(signedPaymentIntentEvent("evt_019", "pi_exact")))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));

    var missingReceipt =
        repository.classifySignedEvent(signedPaymentIntentEvent("evt_041", "pi_exact"));
    assertThat(missingReceipt.candidate()).isNull();
    assertThat(missingReceipt.reconciliationOnly()).isTrue();

    var oldProviderSecond = signedPaymentIntentEvent("evt_062", "pi_exact");
    when(oldProviderSecond.eventCreatedAtEpochSeconds())
        .thenReturn(providerSecond.toEpochSecond() - 1);
    assertThat(repository.classifySignedEvent(oldProviderSecond))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));
    assertThat(repository.classifySignedEvent(signedPaymentIntentEvent("evt_063", "pi_exact")))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));

    // A receipt after consent cannot qualify a success created in the consent second.
    assertThat(repository.classifySignedEvent(signedPaymentIntentEvent("evt_064", "pi_exact")))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));

    var laterSuccess = signedPaymentIntentEvent("evt_027", "pi_exact");
    when(laterSuccess.eventCreatedAtEpochSeconds()).thenReturn(providerSecond.toEpochSecond() + 1);
    var exact = repository.classifySignedEvent(laterSuccess);
    assertThat(exact.reconciliationOnly()).isFalse();
    assertThat(exact.candidate()).isNotNull();
    assertThat(exact.candidate().requestId()).isEqualTo(requestId);
    assertThat(exact.candidate().lifecycleRequestId()).isEqualTo(lifecycleId);
    assertThat(exact.candidate().invoice()).isEqualTo(invoice);
    assertThat(exact.candidate().initialCommandAvailable()).isFalse();

    var absent = new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, false);
    assertThat(repository.classifySignedEvent(signedPaymentIntentEvent("evt_041", "pi_renewal")))
        .isEqualTo(absent);
    assertThat(repository.classifySignedEvent(signedPaymentIntentEvent("evt_052", "pi_unrelated")))
        .isEqualTo(absent);
    assertThat(boundLookups)
        .containsExactly(
            List.of("evt_019", "pi_exact"),
            List.of("evt_041", "pi_exact"),
            List.of("evt_062", "pi_exact"),
            List.of("evt_063", "pi_exact"),
            List.of("evt_064", "pi_exact"),
            List.of("evt_027", "pi_exact"),
            List.of("evt_041", "pi_renewal"),
            List.of("evt_052", "pi_unrelated"));
  }

  private static VerifiedEvent signedPaymentIntentEvent(String eventId, String intentId) {
    var event = mock(VerifiedEvent.class);
    when(event.providerEventId()).thenReturn(eventId);
    when(event.eventType()).thenReturn("payment_intent.succeeded");
    when(event.successfulPaymentIntent())
        .thenReturn(
            new StripeVerifiedPaymentIntent(
                intentId,
                "payment_intent",
                "succeeded",
                false,
                "cus_exact",
                "pm_exact",
                2400L,
                2400L,
                "usd"));
    when(event.livemode()).thenReturn(false);
    when(event.eventCreatedAtEpochSeconds())
        .thenReturn(Instant.parse("2026-11-07T00:01:00Z").getEpochSecond());
    return event;
  }

  @ParameterizedTest
  @CsvSource({
    "0, 0, true, true",
    "0, 1, true, false",
    "19999999999, 0, true, true",
    "20000000000, 0, true, false",
    "0, 0, false, false"
  })
  void retainsOnlyFreshFirstInvoiceObservationsWithoutLosingClockPrecision(
      long readAgeNanos, long observationOffsetNanos, boolean instrumentCurrent, boolean retains) {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    // The last application nanosecond of freshness crosses the next database microsecond.
    var now = Instant.parse("2026-11-07T00:01:00.123456999Z");
    var storedNow = now.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    var intents = mock(AccountSubscriptionIntentRepository.class);
    var repository =
        spy(
            new AccountHostingFirstInvoicePaymentRepository(
                dsl, intents, Clock.fixed(now, ZoneOffset.UTC)));
    var creation = mock(AccountSubscriptionCreationRecord.class);
    var dispatch = mock(ProviderDispatch.class);
    var claim = mock(ProvisioningClaim.class);
    var quote = new AccountHostingPlanQuote("basic", "price_exact", 1, 1, 1, 1);
    var policy = new AccountHostingBillingPolicyRepository.Policy("price_exact", 1, 1, 2400, "usd");
    var providerOperationId = UUID.randomUUID();
    when(creation.requestId()).thenReturn(invoice.creationRequestId());
    when(creation.subscriptionId()).thenReturn(invoice.subscriptionId());
    when(creation.tenantId()).thenReturn(invoice.tenantId());
    when(creation.owner())
        .thenReturn(new OwnerFence(invoice.ownerAccountId(), 1, UUID.randomUUID()));
    when(creation.paymentInstrumentId()).thenReturn(invoice.paymentInstrumentId());
    when(creation.reservedInstrumentVersion()).thenReturn(invoice.instrumentVersion());
    when(creation.providerCustomerId()).thenReturn("cus_exact");
    when(creation.subscriptionProvisioningRequestId()).thenReturn(providerOperationId);
    when(creation.planQuote()).thenReturn(quote);
    when(claim.creation()).thenReturn(creation);
    when(claim.claimedAt()).thenReturn(now.minusSeconds(30));
    when(claim.expiresAt()).thenReturn(now.plusSeconds(30));
    when(claim.attemptId()).thenReturn(UUID.randomUUID());
    when(claim.subscriptionRowVersion()).thenReturn(1L);
    when(dispatch.claim()).thenReturn(claim);
    when(dispatch.readyForProviderIo()).thenReturn(true);
    when(dispatch.providerPaymentMethodId()).thenReturn("pm_exact");
    when(dispatch.expectedBinding("sub_exact"))
        .thenReturn(
            new ExpectedBinding(
                "sub_exact",
                invoice.subscriptionId(),
                "cus_exact",
                "pm_exact",
                "price_exact",
                1,
                OperationType.SUBSCRIPTION_PROVISIONING,
                providerOperationId,
                false));
    var current = mock(AccountSubscriptionCurrentRecord.class);
    when(current.status()).thenReturn("provisioning");
    when(current.rowVersion()).thenReturn(1L);
    when(intents.lockForLifecycle(invoice.creationRequestId(), 1)).thenReturn(current);
    when(dsl.fetchOne(
            AccountHostingFirstInvoicePaymentRepository.CURRENT_RESERVED_INSTRUMENT_SQL,
            invoice.ownerAccountId(),
            invoice.paymentInstrumentId(),
            invoice.instrumentVersion(),
            invoice.providerCustomerId(),
            invoice.providerPaymentMethodId()))
        .thenReturn(instrumentCurrent ? mock(Record.class) : null);
    var policyRow =
        row(
            Map.of(
                "provider_price_id", "price_exact",
                "policy_version", 1L,
                "quantity", 1L,
                "amount", 2400L,
                "currency", "usd"));
    when(dsl.fetchOne(anyString(), eq("price_exact"))).thenReturn(policyRow);
    var databaseClock = mock(Record.class);
    when(databaseClock.get(0, java.time.OffsetDateTime.class)).thenReturn(storedNow);
    when(dsl.fetchSingle("SELECT clock_timestamp()")).thenReturn(databaseClock);
    doReturn(null).when(repository).findAwaitingPayment(claim);
    doReturn(invoice).when(repository).find(invoice.subscriptionId());
    when(dsl.execute(anyString(), any(Object[].class))).thenReturn(1);

    var observation = mock(Observation.class);
    when(observation.expiresAt()).thenReturn(invoice.expiresAt());
    when(observation.observedAt()).thenReturn(now.plusNanos(observationOffsetNanos));
    when(observation.readStartedAt()).thenReturn(now.minusNanos(readAgeNanos));
    when(observation.providerSubscriptionId()).thenReturn("sub_exact");
    when(observation.providerCustomerId()).thenReturn("cus_exact");
    when(observation.providerPaymentMethodId()).thenReturn("pm_exact");
    when(observation.providerPriceId()).thenReturn("price_exact");
    when(observation.providerQuantity()).thenReturn(1L);
    when(observation.invoiceId()).thenReturn("in_exact");
    when(observation.paymentIntentId()).thenReturn("pi_exact");
    when(observation.amount()).thenReturn(2400L);
    when(observation.currency()).thenReturn("usd");

    if (retains) {
      assertThat(repository.retainAwaitingPayment(dispatch, "sub_exact", observation))
          .isSameAs(invoice);
      String quoteDigest = quote.digest();
      String policyDigest = policy.digest();
      UUID attemptId = claim.attemptId();
      String checkoutDigest =
          new AccountHostingFirstInvoicePayment(
                  invoice.subscriptionId(),
                  invoice.creationRequestId(),
                  invoice.tenantId(),
                  invoice.ownerAccountId(),
                  invoice.paymentInstrumentId(),
                  invoice.instrumentVersion(),
                  "sub_exact",
                  "cus_exact",
                  "pm_exact",
                  "in_exact",
                  "pi_exact",
                  2400,
                  "usd",
                  quoteDigest,
                  "price_exact",
                  1,
                  1,
                  policyDigest,
                  false,
                  now,
                  invoice.expiresAt())
              .digest();
      verify(dsl)
          .execute(
              startsWith("INSERT INTO subscription_provider_history"),
              eq("sub_exact"),
              eq(invoice.subscriptionId()),
              eq(invoice.creationRequestId()),
              eq(providerOperationId),
              eq(storedNow),
              eq(checkoutDigest));
      verify(dsl)
          .execute(
              startsWith("INSERT INTO subscription_first_invoices"),
              eq(invoice.subscriptionId()),
              eq(invoice.creationRequestId()),
              eq(invoice.tenantId()),
              eq(invoice.ownerAccountId()),
              eq(invoice.paymentInstrumentId()),
              eq(invoice.instrumentVersion()),
              eq(invoice.providerSubscriptionId()),
              eq(invoice.providerCustomerId()),
              eq(invoice.providerPaymentMethodId()),
              eq(invoice.invoiceId()),
              eq(invoice.paymentIntentId()),
              eq(invoice.amount()),
              eq(invoice.currency()),
              eq(quoteDigest),
              eq(invoice.providerPriceId()),
              eq(invoice.providerQuantity()),
              eq(invoice.billingPolicyVersion()),
              eq(policyDigest),
              eq(invoice.livemode()),
              eq(storedNow),
              eq(invoice.expiresAt().atOffset(ZoneOffset.UTC)),
              eq(checkoutDigest));
      verify(dsl)
          .execute(
              startsWith("UPDATE subscription SET provider_subscription_id"),
              eq("sub_exact"),
              eq(invoice.subscriptionId()),
              eq(1L));
      // Freshness is earlier than both the claim and invoice deadlines in these cases.
      var retainedObservationDeadline =
          now.minusNanos(readAgeNanos)
              .plusSeconds(20)
              .truncatedTo(ChronoUnit.MICROS)
              .atOffset(ZoneOffset.UTC);
      assertThat(storedNow).isBefore(retainedObservationDeadline);
      verify(dsl)
          .execute(
              argThat(sql ->
                  sql.startsWith(
                          "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT'")
                      && sql.contains("clock_timestamp() < ?::timestamptz")),
              eq(invoice.creationRequestId()),
              eq(attemptId),
              eq(retainedObservationDeadline));
    } else {
      assertThatThrownBy(() -> repository.retainAwaitingPayment(dispatch, "sub_exact", observation))
          .isInstanceOf(FenceRejectedException.class);
      verify(dsl, never()).execute(anyString(), any(Object[].class));
    }
  }

  @Test
  void retainedCheckoutCustodyRemainsReadableAfterWalletVersionStopsPayment() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var policy = new AccountHostingBillingPolicyRepository.Policy("price_exact", 1, 1, 2400, "usd");
    var invoice =
        invoice(
            "in_exact",
            "pi_exact",
            2400,
            "usd",
            UUID.randomUUID(),
            policy.digest(),
            Instant.parse("2026-11-07T23:00:00Z"));
    var claim = mock(ProvisioningClaim.class);
    var creation = mock(AccountSubscriptionCreationRecord.class);
    var quote = mock(AccountHostingPlanQuote.class);
    when(claim.creation()).thenReturn(creation);
    when(creation.planQuote()).thenReturn(quote);
    when(quote.providerPriceId()).thenReturn(invoice.providerPriceId());
    when(quote.providerQuantity()).thenReturn(invoice.providerQuantity());
    when(quote.digest()).thenReturn(invoice.quoteDigest());
    var commercial =
        row(
            Map.of(
                "provider_price_id", invoice.providerPriceId(),
                "policy_version", invoice.billingPolicyVersion(),
                "quantity", invoice.providerQuantity(),
                "amount", invoice.amount(),
                "currency", invoice.currency()));
    when(dsl.fetchOne(
            startsWith("SELECT v.* FROM account_hosting_billing_policy_current"),
            eq(invoice.providerPriceId())))
        .thenReturn(commercial);
    var repository =
        spy(
            new AccountHostingFirstInvoicePaymentRepository(
                dsl,
                mock(AccountSubscriptionIntentRepository.class),
                Clock.fixed(invoice.capturedAt(), ZoneOffset.UTC)));
    doReturn(invoice).when(repository).findAwaitingPayment(claim);
    when(dsl.fetchOne(
            AccountHostingFirstInvoicePaymentRepository.CURRENT_RESERVED_INSTRUMENT_SQL,
            invoice.ownerAccountId(),
            invoice.paymentInstrumentId(),
            invoice.instrumentVersion(),
            invoice.providerCustomerId(),
            invoice.providerPaymentMethodId()))
        .thenReturn(mock(Record.class), (Record) null);

    var databaseClock = mock(Record.class);
    when(databaseClock.get(0, OffsetDateTime.class))
        .thenReturn(invoice.capturedAt().atOffset(ZoneOffset.UTC));
    when(dsl.fetchSingle("SELECT clock_timestamp()")).thenReturn(databaseClock);

    assertThat(repository.findPayableAwaitingPayment(claim)).isSameAs(invoice);
    verify(dsl).fetchSingle("SELECT clock_timestamp()");
    assertThatThrownBy(() -> repository.findPayableAwaitingPayment(claim))
        .isInstanceOf(FenceRejectedException.class);
    assertThat(repository.findAwaitingPayment(claim)).isSameAs(invoice);
    verify(dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void onlyExactCurrentAwaitingPaymentSourcePermitsCommandPreparationOrSecretReadback() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    Record row = mock(Record.class);
    when(dsl.fetchOne(
            AccountHostingFirstInvoicePaymentRepository.AWAITING_PAYMENT_SQL,
            invoice.subscriptionId(),
            invoice.creationRequestId()))
        .thenReturn(row);
    when(row.get("status", String.class)).thenReturn("provisioning");
    when(row.get("phase", String.class)).thenReturn("AWAITING_PAYMENT");
    when(row.get("row_version", Long.class)).thenReturn(3L);
    when(row.get("provider_subscription_id", String.class)).thenReturn("sub_exact");
    payments.requireAwaitingPayment(invoice, 3);
    for (String status : new String[] {"active", "trialing", "canceled"}) {
      when(row.get("status", String.class)).thenReturn(status);
      assertThatThrownBy(() -> payments.requireAwaitingPayment(invoice, 3))
          .isInstanceOf(IllegalStateException.class);
    }
    when(row.get("status", String.class)).thenReturn("provisioning");
    when(row.get("phase", String.class)).thenReturn("CONFIRMED");
    assertThatThrownBy(() -> payments.requireAwaitingPayment(invoice, 3))
        .isInstanceOf(IllegalStateException.class);
    when(row.get("phase", String.class)).thenReturn("AWAITING_PAYMENT");
    assertThatThrownBy(() -> payments.requireAwaitingPayment(invoice, 4))
        .isInstanceOf(IllegalStateException.class);
    when(row.get("provider_subscription_id", String.class)).thenReturn("sub_replacement");
    assertThatThrownBy(() -> payments.requireAwaitingPayment(invoice, 3))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void commercialZeroNegativeAmbiguousCurrencyAndNewProviderIdentifiersAreNotAccepted() {
    assertThatThrownBy(() -> invoice("in_exact", "pi_exact", 0, "usd", 2400, "usd"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> invoice("in_exact", "pi_exact", -1, "usd", 2400, "usd"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> invoice("in_exact", "pi_exact", 2400, "USD", 2400, "usd"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> invoice("in_exact", "cs_newCheckout", 2400, "usd"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void freshConsentRecoversCrashBeforeCommandClaimAndKeepsEveryOriginalIdentity() {
    var f = new RenewalFixture();
    var prepared = f.renew();
    verify(f.dsl)
        .fetchOne(
            AccountHostingFirstInvoicePaymentRepository.CURRENT_RESERVED_INSTRUMENT_SQL,
            f.invoice.ownerAccountId(),
            f.invoice.paymentInstrumentId(),
            f.invoice.instrumentVersion(),
            f.invoice.providerCustomerId(),
            f.invoice.providerPaymentMethodId());
    assertThat(prepared.requestId()).isEqualTo(f.originalId);
    assertThat(prepared.providerIdempotencyId()).isEqualTo(f.providerId);
    assertThat(prepared.lifecycleRequestId()).isEqualTo(f.lifecycleId);
    assertThat(prepared.invoice()).isEqualTo(f.invoice);
    assertThat(prepared.authorizationVersion()).isEqualTo(2);
    var dispatch = f.repository.readDispatch(prepared, f.invoice.ownerAccountId());
    assertThat(dispatch.provisioningOperationId())
        .isEqualTo(f.provisioningOperationId)
        .isNotEqualTo(f.invoice.creationRequestId());
    assertThat(dispatch.takeInitialCommandPermission()).isTrue();
    var claim =
        f.repository.claimCommand(
            dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY);
    assertThat(claim).isNotNull();
    assertThat(claim.takePermission(prepared)).isFalse();
    assertThat(claim.takePermission(dispatch)).isTrue();
    assertThat(claim.takePermission(dispatch)).isFalse();
    assertThat(
            f.repository.claimCommand(
                dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"55P03", "57014"})
  void freshCheckoutInstrumentReadPreservesBindingAndOnlyMapsLockRefusal(String sqlState) {
    var f = new RenewalFixture();
    UUID account = f.invoice.ownerAccountId();
    UUID instrument = f.invoice.paymentInstrumentId();
    String accountSql = "SELECT account_uuid FROM accounts WHERE account_uuid = ? FOR UPDATE";
    String customerSql = "SELECT * FROM billing_customer WHERE account_uuid = ? FOR UPDATE";
    String walletSql =
        "SELECT * FROM payment_instrument WHERE account_uuid = ? AND instrument_uuid = ? FOR UPDATE";
    doReturn(row(Map.of("account_uuid", account))).when(f.dsl).fetchOne(accountSql, account);
    var timestamp = f.invoice.capturedAt().atOffset(ZoneOffset.UTC);
    doReturn(
            row(
                Map.of(
                    "account_uuid",
                    account,
                    "customer_provisioning_request_id",
                    UUID.randomUUID(),
                    "provider_idempotency_id",
                    UUID.randomUUID(),
                    "row_version",
                    1L,
                    "state",
                    "UNCONFIRMED",
                    "change_request_id",
                    UUID.randomUUID(),
                    "observation",
                    "NONE",
                    "created_at",
                    timestamp,
                    "updated_at",
                    timestamp)))
        .when(f.dsl)
        .fetchOne(customerSql, account);
    var synthetic =
        new org.jooq.exception.DataAccessException(
            "synthetic wallet read refusal", new java.sql.SQLException("fixture", sqlState));
    org.mockito.Mockito.doThrow(synthetic)
        .when(f.dsl)
        .fetchOne(walletSql + " NOWAIT", account, instrument);
    var wallet = new AccountPaymentInstrumentRepository(f.dsl);

    var refusal = assertThatThrownBy(() -> wallet.findForFreshCheckoutProof(account, instrument));
    if ("55P03".equals(sqlState)) {
      refusal.isExactlyInstanceOf(
          AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy.class);
    } else {
      refusal.isSameAs(synthetic);
    }
    var order = org.mockito.Mockito.inOrder(f.dsl);
    order.verify(f.dsl).fetchOne(accountSql, account);
    order.verify(f.dsl).fetchOne(customerSql, account);
    order.verify(f.dsl).fetchOne(walletSql + " NOWAIT", account, instrument);
    verify(f.dsl, never()).fetchOne(walletSql, account, instrument);

    doReturn((Record) null).when(f.dsl).fetchOne(walletSql, account, instrument);
    wallet.findByOwnerForUpdate(account, instrument);
    verify(f.dsl).fetchOne(walletSql, account, instrument);
  }

  @Test
  void freshBillingProofRequiresTheOriginalReservedInstrument() {
    var f = new RenewalFixture();
    doReturn(f.invoice).when(f.repository).find(f.invoice.subscriptionId());
    doReturn(row(Map.of("row_version", 3L)))
        .when(f.dsl)
        .fetchOne(
            "SELECT row_version FROM subscription WHERE subscription_id = ? AND account_uuid = ?"
                + " AND superseded_at IS NULL",
            f.invoice.subscriptionId(),
            f.invoice.ownerAccountId());
    org.mockito.Mockito.doCallRealMethod()
        .when(f.repository)
        .requireOwner(f.invoice.subscriptionId(), f.invoice.ownerAccountId());
    doReturn(
            row(
                Map.of(
                    "status", "provisioning",
                    "phase", "AWAITING_PAYMENT",
                    "provider_subscription_id", f.invoice.providerSubscriptionId())))
        .when(f.dsl)
        .fetchOne(
            AccountHostingFirstInvoicePaymentRepository.AWAITING_PAYMENT_SQL,
            f.invoice.subscriptionId(),
            f.invoice.creationRequestId());

    var binding =
        new AccountSubscriptionIntentRepository.CheckoutBinding(
            mock(AccountSubscriptionCurrentRecord.class),
            3L,
            AccountPaymentInstrumentRecord.State.ATTACHABLE);
    var versionChanged =
        new AccountSubscriptionIntentRepository.CheckoutBinding(
            binding.subscription(), 4L, binding.instrumentState());
    var stateChanged =
        new AccountSubscriptionIntentRepository.CheckoutBinding(
            binding.subscription(),
            binding.instrumentVersion(),
            AccountPaymentInstrumentRecord.State.UNAVAILABLE);
    when(f.intents.observeCheckoutBinding(f.invoice.creationRequestId(), 3L)).thenReturn(binding);
    when(f.intents.lockForFreshCheckoutProof(f.invoice.creationRequestId(), 3L))
        .thenReturn(versionChanged, stateChanged, binding, binding, binding);
    var observed =
        f.repository.readReauthenticationOwnerBinding(
            f.invoice.subscriptionId(), f.invoice.ownerAccountId());
    verify(f.intents, never()).lockForLifecycle(any(), org.mockito.ArgumentMatchers.anyLong());
    verify(f.intents, never())
        .lockForFreshCheckoutProof(any(), org.mockito.ArgumentMatchers.anyLong());
    for (String changedField : List.of("version", "state")) {
      assertThatThrownBy(() ->
              f.repository.requireReauthenticationEligible(observed, f.invoice.ownerAccountId()))
          .as("a wallet %s change alone must refuse the snapshot", changedField)
          .isExactlyInstanceOf(
              AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy.class);
      verify(f.dsl, never())
          .fetchSingle(
              "SELECT account_try_lock_first_invoice_intent(?, ?)",
              f.invoice.paymentIntentId(),
              f.invoice.livemode());
    }

    var intentLock = mock(Record.class);
    when(intentLock.get(0, Boolean.class)).thenReturn(false, true);
    when(f.dsl.fetchSingle(
            "SELECT account_try_lock_first_invoice_intent(?, ?)",
            f.invoice.paymentIntentId(),
            f.invoice.livemode()))
        .thenReturn(intentLock);

    assertThatThrownBy(() ->
            f.repository.requireReauthenticationEligible(observed, f.invoice.ownerAccountId()))
        .isExactlyInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy.class);
    verify(f.dsl, never())
        .fetchSingle(
            "SELECT account_first_invoice_signed_success_retained(?, ?)",
            f.invoice.paymentIntentId(),
            f.invoice.livemode());

    f.repository.requireReauthenticationEligible(observed, f.invoice.ownerAccountId());
    verify(f.dsl).fetchSingle("SELECT clock_timestamp()");

    f.reservedInstrumentCurrent = false;
    assertThatThrownBy(() ->
            f.repository.requireReauthenticationEligible(observed, f.invoice.ownerAccountId()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(f.repository.requireOwner(f.invoice.subscriptionId(), f.invoice.ownerAccountId()))
        .isEqualTo(f.invoice);
    verify(f.intents, org.mockito.Mockito.times(5))
        .lockForFreshCheckoutProof(f.invoice.creationRequestId(), 3L);
    verify(f.intents).lockForLifecycle(f.invoice.creationRequestId(), 3L);
    verify(f.dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void changedReservedInstrumentCannotConsumeCommandClaim() {
    var f = new RenewalFixture();
    var prepared = f.renew();
    var dispatch = f.repository.readDispatch(prepared, f.invoice.ownerAccountId());
    f.reservedInstrumentCurrent = false;

    assertThatThrownBy(() ->
            f.repository.claimCommand(
                dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(f.commandClaimed).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void claimedDispatchRequiresCurrentReservedInstrument(boolean instrumentCurrent) {
    var f = new RenewalFixture();
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());
    var claim =
        f.repository.claimCommand(
            dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY);
    Instant bearerExpiresAt = RenewalFixture.NOW.plusSeconds(30);
    assertThat(claim.takePermission(dispatch)).isTrue();
    f.reservedInstrumentCurrent = instrumentCurrent;

    if (instrumentCurrent) {
      f.repository.authorizeClaimedDispatch(
          dispatch, claim, f.invoice.ownerAccountId(), f.evidence, COMMAND_BUDGET, bearerExpiresAt);
    } else {
      assertThatThrownBy(() ->
              f.repository.authorizeClaimedDispatch(
                  dispatch,
                  claim,
                  f.invoice.ownerAccountId(),
                  f.evidence,
                  COMMAND_BUDGET,
                  bearerExpiresAt))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact current first-invoice owner/payment evidence refused");
    }
    assertThat(f.commandClaimed).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"true, false", "false, false", "false, true"})
  void retainedSignedSuccessRefusesClaimAndFinalAuthorization(
      boolean retainedBeforeClaim, boolean expiredAtFinalAuthorization) {
    var f = new RenewalFixture();
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());
    var bearerExpiry = RenewalFixture.NOW.plusSeconds(8);
    f.signedSuccessRetained = retainedBeforeClaim;
    if (retainedBeforeClaim) {
      assertThatThrownBy(() ->
              f.repository.claimCommand(
                  dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, bearerExpiry))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact current first-invoice owner/payment evidence refused");
      assertThat(f.commandClaimed).isFalse();
      return;
    }
    var claim =
        f.repository.claimCommand(
            dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, bearerExpiry);
    assertThat(claim.takePermission(dispatch)).isTrue();
    f.signedSuccessRetained = true;
    if (expiredAtFinalAuthorization) {
      var dbClock = mock(Record.class);
      when(dbClock.get(0, OffsetDateTime.class)).thenReturn(bearerExpiry.atOffset(ZoneOffset.UTC));
      when(f.dsl.fetchSingle("SELECT clock_timestamp()")).thenReturn(dbClock);
    }
    var refusal =
        assertThatThrownBy(() ->
            f.repository.authorizeClaimedDispatch(
                dispatch,
                claim,
                f.invoice.ownerAccountId(),
                f.evidence,
                COMMAND_BUDGET,
                bearerExpiry));
    if (expiredAtFinalAuthorization) {
      refusal.isInstanceOf(VerificationException.class);
    } else {
      refusal
          .isExactlyInstanceOf(
              AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained.class)
          .hasMessage("Exact current first-invoice owner/payment evidence refused");
    }
    assertThat(f.commandClaimed).isTrue();
  }

  @Test
  void retainedSignedSuccessRefusesFreshRenewalButKeepsExactReplay() {
    var f = new RenewalFixture();
    f.signedSuccessRetained = true;
    assertThatThrownBy(f::renew)
        .isExactlyInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(f.authorizations).isEmpty();

    f.signedSuccessRetained = false;
    var original = f.renew();
    f.signedSuccessRetained = true;
    var replay = f.renew();
    assertThat(replay.authorizationRequestId()).isEqualTo(original.authorizationRequestId());
    assertThat(replay.authorizationVersion()).isEqualTo(original.authorizationVersion());
    assertThat(f.authorizations).hasSize(1);
  }

  @Test
  void claimedDispatchRefusesBearerExpiredAtDatabaseReadback() {
    var f = new RenewalFixture();
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());
    Instant bearerExpiry = RenewalFixture.NOW.plusSeconds(8);
    var claim =
        f.repository.claimCommand(
            dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, bearerExpiry);
    assertThat(claim.takePermission(dispatch)).isTrue();
    f.databaseClaimTime = bearerExpiry;

    assertThatThrownBy(() ->
            f.repository.authorizeClaimedDispatch(
                dispatch,
                claim,
                f.invoice.ownerAccountId(),
                f.evidence,
                COMMAND_BUDGET,
                bearerExpiry))
        .isInstanceOf(VerificationException.class);
    assertThat(f.commandClaimed).isTrue();
  }

  @Test
  void ownerHeldInvoiceWithoutOriginalConfirmationRefusesFollowupRenewal() {
    var f = new RenewalFixture();
    f.originalConfirmationPresent = false;

    assertThat(f.invoice.invoiceId()).isEqualTo("in_exact");
    assertThat(f.invoice.paymentIntentId()).isEqualTo("pi_exact");
    assertThatThrownBy(f::renew)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(f.commandClaimed).isFalse();
    assertThat(f.authorizations).isEmpty();
  }

  @Test
  void commandClaimRequiresDatabaseTimeToLeaveStrictlyMoreThanTheTransportBudget() {
    var f = new RenewalFixture();
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());
    var actor = f.invoice.ownerAccountId();
    Instant threshold = dispatch.validUntil().minus(COMMAND_BUDGET);

    f.databaseClaimTime = threshold.plusMillis(1);
    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNull();
    f.databaseClaimTime = threshold;
    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNull();
    assertThat(f.commandClaimed).isFalse();
    f.databaseClaimTime = threshold.minusMillis(1);
    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNotNull();
  }

  @Test
  void commandClaimAtBearerHeadroomBoundaryLeavesOriginalCommandUnclaimed() {
    var f = new RenewalFixture();
    var actor = f.invoice.ownerAccountId();
    var dispatch = f.repository.readDispatch(f.renew(), actor);
    Instant bearerExpiry = RenewalFixture.NOW.plusSeconds(10);
    f.databaseClaimTime = bearerExpiry.minus(COMMAND_BUDGET);

    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, bearerExpiry)).isNull();
    assertThat(f.commandClaimed).isFalse();
    f.databaseClaimTime = bearerExpiry;
    assertThatThrownBy(
            () -> f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, bearerExpiry))
        .isInstanceOf(VerificationException.class);
    assertThat(f.commandClaimed).isFalse();
    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNotNull();
  }

  @Test
  void expiredInvoiceRefusesBeforeCreatingAnOriginalCommandClaim() {
    var f = new RenewalFixture();
    var actor = f.invoice.ownerAccountId();
    var dispatch = f.repository.readDispatch(f.renew(), actor);
    when(f.clock.instant()).thenReturn(f.invoice.expiresAt());

    assertThatThrownBy(
            () -> f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isExactlyInstanceOf(AccountHostingFirstInvoicePaymentRepository.HandoffExpired.class);
    assertThat(f.commandClaimed).isFalse();
  }

  @Test
  void finalAuthorizationRequiresBearerHeadroomWithoutReleasingTheOriginalClaim() {
    var f = new RenewalFixture();
    var actor = f.invoice.ownerAccountId();
    var dispatch = f.repository.readDispatch(f.renew(), actor);
    Instant bearerExpiry = RenewalFixture.NOW.plusSeconds(30);
    var claim = f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, bearerExpiry);
    assertThat(claim.takePermission(dispatch)).isTrue();
    Instant cutoff = bearerExpiry.minus(COMMAND_BUDGET);

    f.databaseClaimTime = cutoff.minusMillis(1);
    f.repository.authorizeClaimedDispatch(
        dispatch, claim, actor, f.evidence, COMMAND_BUDGET, bearerExpiry);
    f.databaseClaimTime = cutoff;
    assertThatThrownBy(() ->
            f.repository.authorizeClaimedDispatch(
                dispatch, claim, actor, f.evidence, COMMAND_BUDGET, bearerExpiry))
        .isInstanceOfSatisfying(
            ClaimBearerBudgetRefused.class, refusal -> refusal.requireClaim(claim))
        .hasMessage("The original bearer lacks the required confirmation transport window");
    assertThat(f.commandClaimed).isTrue();
  }

  @Test
  void canceledReconciliationStatusRequiresConflictEligibleAmountsWithoutNarrowingProvisioning() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    Record found = mock(Record.class);
    when(found.get(0, Boolean.class)).thenReturn(true);
    when(dsl.fetchSingle(
            startsWith("SELECT EXISTS ("), eq(invoice.subscriptionId()), eq(invoice.digest())))
        .thenAnswer(call -> {
          assertThat(call.<String>getArgument(0))
              .contains(
                  "(payment.intent->'amount')::jsonb = to_jsonb(invoice.amount)",
                  "(payment.intent->'amount_received')::jsonb = to_jsonb(invoice.amount)",
                  "AND (subscription.status <> 'canceled' OR\n"
                      + "  (consent.request_id IS NULL\n"
                      + "    AND intake.received_at >= invoice.captured_at\n"
                      + "    AND btrim((payment.intent->'amount')::text, E' \t\r\n') = invoice.amount::text\n"
                      + "    AND btrim((payment.intent->'amount_received')::text, E' \t\r\n') = invoice.amount::text))");
          return found;
        });
    assertThat(payments.hasReconciliationOnlySignedSuccessIntake(invoice)).isTrue();
  }

  @Test
  void ownerCancellationReadRequiresTheExactFailedOperationAndCurrentReceipt() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    UUID failedRequestId = UUID.randomUUID();
    when(dsl.fetchOne(
            startsWith("SELECT 1 FROM subscription_lifecycle_terminal_resolutions"),
            eq(failedRequestId),
            eq(invoice.subscriptionId()),
            eq(invoice.creationRequestId()),
            eq(invoice.tenantId()),
            eq(invoice.ownerAccountId()),
            eq(true)))
        .thenAnswer(call -> {
          assertThat(call.<String>getArgument(0))
              .contains(
                  "s.current_receipt_request_id = resolution.resolution_request_id",
                  "receipt.receipt_digest = resolution.receipt_digest",
                  "resolution.state = 'COMMITTED'",
                  "receipt.status = 'canceled'");
          return mock(Record.class);
        });

    assertThat(payments.hasCommittedCancellationForPaidFailure(invoice, failedRequestId)).isTrue();
    assertThat(payments.hasCommittedCancellationForPaidFailure(invoice, UUID.randomUUID()))
        .isFalse();
  }

  @Test
  void exactRenewalReplayIsReadOnlyAndChangedEvidenceOrVersionCannotRearmIt() {
    var f = new RenewalFixture();
    f.renew();
    assertThat(f.renew().takeInitialCommandPermission()).isFalse();
    verify(f.dsl).execute(anyString(), any(Object[].class));
    when(f.evidence.evidenceId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    when(f.evidence.evidenceId()).thenReturn(f.evidenceId);
    assertThatThrownBy(() ->
            f.repository.renewAuthorization(
                f.invoice.ownerAccountId(),
                f.originalId,
                f.authorizationId,
                f.invoice.subscriptionId(),
                3,
                2,
                f.invoice.digest(),
                f.evidence))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void renewalAndExactReplayBothRequireOriginalOperationFence() {
    var f = new RenewalFixture();
    f.operationFencePresent = false;
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);

    f.operationFencePresent = true;
    f.renew();
    f.operationFencePresent = false;
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    verify(f.dsl).execute(anyString(), any(Object[].class));
  }

  @Test
  void changedConsentOriginalIdentityOrWrongPurposeCannotRenew() {
    var f = new RenewalFixture();
    assertThatThrownBy(() ->
            f.repository.renewAuthorization(
                f.invoice.ownerAccountId(),
                UUID.randomUUID(),
                f.authorizationId,
                f.invoice.subscriptionId(),
                3,
                1,
                f.invoice.digest(),
                f.evidence))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            f.repository.renewAuthorization(
                f.invoice.ownerAccountId(),
                f.originalId,
                f.authorizationId,
                f.invoice.subscriptionId(),
                3,
                1,
                "sha256:" + "c".repeat(64),
                f.evidence))
        .isInstanceOf(IllegalStateException.class);
    when(f.evidence.purpose()).thenReturn(AccountRecentReauthenticationPolicy.PURPOSE);
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    when(f.evidence.purpose()).thenReturn(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    when(f.evidence.creationOperationId()).thenReturn(f.originalId);
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    when(f.evidence.creationOperationId()).thenReturn(f.authorizationId);
    when(f.evidence.accountId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    assertThat(f.authorizations).isEmpty();
  }

  @Test
  void exactExpiryStaleRowAndLosingAuthorizationFenceRefuse() {
    var f = new RenewalFixture();
    when(f.evidence.issuedAt()).thenReturn(RenewalFixture.NOW.minusSeconds(115));
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    when(f.evidence.issuedAt()).thenReturn(RenewalFixture.NOW);
    f.currentRowVersion = 4;
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    f.currentRowVersion = 3;
    f.latestVersion = 2;
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
    assertThat(f.authorizations).isEmpty();
  }

  @Test
  void laterRenewalCannotRepeatAnAlreadyClaimedOrAmbiguousCommand() {
    var f = new RenewalFixture();
    f.commandClaimed = true;
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());
    assertThat(
            f.repository.claimCommand(
                dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNull();
    f.latestVersion = 3;
    assertThatThrownBy(() -> f.repository.readDispatch(dispatch, f.invoice.ownerAccountId()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            f.repository.claimCommand(
                dispatch, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void freshAuthorizationAfterExpiredConsentKeepsClaimedOriginalCommandUnrepeatable() {
    var f = new RenewalFixture();
    Instant priorAuthorizationExpiry = RenewalFixture.NOW.plusSeconds(115);
    f.seedAuthorization(f.originalId, 1, priorAuthorizationExpiry);
    when(f.clock.instant()).thenReturn(priorAuthorizationExpiry.plusSeconds(1));
    when(f.evidence.issuedAt()).thenReturn(priorAuthorizationExpiry.plusSeconds(1));
    f.commandClaimed = true;
    assertThat(priorAuthorizationExpiry).isBefore(f.clock.instant());

    var prepared = f.renew();
    assertThat(prepared.requestId()).isEqualTo(f.originalId);
    assertThat(prepared.providerIdempotencyId()).isEqualTo(f.providerId);
    assertThat(prepared.lifecycleRequestId()).isEqualTo(f.lifecycleId);
    assertThat(prepared.authorizationRequestId()).isEqualTo(f.authorizationId);
    assertThat(prepared.authorizationVersion()).isEqualTo(2);

    var renewed = f.repository.readDispatch(prepared, f.invoice.ownerAccountId());
    assertThat(renewed.requestId()).isEqualTo(f.originalId);
    assertThat(renewed.providerIdempotencyId()).isEqualTo(f.providerId);
    assertThat(renewed.lifecycleRequestId()).isEqualTo(f.lifecycleId);
    assertThat(renewed.authorizationRequestId()).isEqualTo(f.authorizationId);
    assertThat(
            f.repository.claimCommand(
                renewed, f.invoice.ownerAccountId(), COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNull();
    assertThat(f.authorizations).hasSize(2);
  }

  @Test
  void authorizationAndOriginalInvoiceExactDeadlinesCannotBeExtendedByRenewal() {
    var f = new RenewalFixture();
    var prepared = f.renew();
    when(f.clock.instant()).thenReturn(RenewalFixture.NOW.plusSeconds(115));
    assertThatThrownBy(() -> f.repository.readDispatch(prepared, f.invoice.ownerAccountId()))
        .isInstanceOf(IllegalStateException.class);
    when(f.clock.instant()).thenReturn(f.invoice.expiresAt());
    when(f.evidence.issuedAt()).thenReturn(f.invoice.expiresAt());
    assertThatThrownBy(f::renew)
        .isExactlyInstanceOf(AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired.class);
    assertThatThrownBy(() ->
            f.repository.prepareConfirmation(
                f.invoice.ownerAccountId(),
                f.originalId,
                f.invoice.subscriptionId(),
                f.currentRowVersion,
                f.invoice.digest(),
                f.evidence))
        .isExactlyInstanceOf(AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired.class);
  }

  @Test
  void finalOwnerReadTypesTheElapsedOriginalInvoiceButNotAnObsoleteAuthorization() {
    var f = new RenewalFixture(RenewalFixture.NOW.plusSeconds(30));
    var dispatch = f.repository.readDispatch(f.renew(), f.invoice.ownerAccountId());

    when(f.clock.instant()).thenReturn(f.invoice.expiresAt());
    assertThatThrownBy(() ->
            f.repository.validateHandoffAuthorization(
                dispatch, f.invoice.ownerAccountId(), f.evidence))
        .isExactlyInstanceOf(AccountHostingFirstInvoicePaymentRepository.HandoffExpired.class);

    f.latestVersion++;
    assertThatThrownBy(() ->
            f.repository.validateHandoffAuthorization(
                dispatch, f.invoice.ownerAccountId(), f.evidence))
        .isExactlyInstanceOf(IllegalStateException.class);
  }

  @Test
  void freshRenewalThirtySecondsBeforeInvoiceExpiryIsCappedAtOriginalInvoiceExpiry() {
    var invoiceBound = new RenewalFixture(RenewalFixture.NOW.plusSeconds(30));
    Instant observedConsentTime = RenewalFixture.NOW.plusSeconds(1);
    var dbClock = mock(Record.class);
    when(dbClock.get(0, OffsetDateTime.class))
        .thenReturn(observedConsentTime.atOffset(ZoneOffset.UTC));
    when(invoiceBound.dsl.fetchSingle("SELECT clock_timestamp()")).thenReturn(dbClock);
    var capped = invoiceBound.renew();
    assertThat(invoiceBound.evidence.issuedAt().plusSeconds(115L))
        .isAfter(invoiceBound.invoice.expiresAt());
    assertThat(capped.validUntil()).isEqualTo(invoiceBound.invoice.expiresAt());
    assertThat(
            invoiceBound
                .authorizations
                .get(invoiceBound.authorizationId)
                .get("consented_at", OffsetDateTime.class)
                .toInstant())
        .isEqualTo(observedConsentTime);
    verify(invoiceBound.dsl).fetchSingle("SELECT clock_timestamp()");
  }

  /** Controlled SQL results exercise the owner methods, not physical PostgreSQL constraints. */
  private static final class RenewalFixture {
    static final Instant NOW = Instant.parse("2026-11-07T00:00:00Z");
    final UUID originalId = UUID.randomUUID(),
        authorizationId = UUID.randomUUID(),
        evidenceId = UUID.randomUUID(),
        providerId = UUID.randomUUID(),
        lifecycleId = UUID.randomUUID();
    final DSLContext dsl = mock(DSLContext.class);
    final Clock clock = mock(Clock.class);
    final AccountSubscriptionIntentRepository intents =
        mock(AccountSubscriptionIntentRepository.class);
    final AccountRecentReauthenticationEvidence evidence =
        mock(AccountRecentReauthenticationEvidence.class);
    final Map<UUID, Record> authorizations = new HashMap<>();
    final UUID provisioningOperationId = UUID.randomUUID();
    final AccountHostingFirstInvoicePayment invoice;
    final AccountHostingFirstInvoicePaymentRepository repository;
    long latestVersion = 1;
    long currentRowVersion = 3;
    boolean commandClaimed;
    boolean originalConfirmationPresent = true;
    boolean operationFencePresent = true;
    boolean reservedInstrumentCurrent = true;
    boolean signedSuccessRetained;
    Instant databaseClaimTime = NOW;

    RenewalFixture() {
      this(NOW.plusSeconds(23 * 60 * 60));
    }

    RenewalFixture(Instant invoiceExpiresAt) {
      Record consentClock = mock(Record.class);
      when(consentClock.get(0, OffsetDateTime.class))
          .thenAnswer(ignored -> clock.instant().atOffset(ZoneOffset.UTC));
      when(dsl.fetchSingle("SELECT clock_timestamp()")).thenReturn(consentClock);
      TransactionSynchronizationManager.setActualTransactionActive(true);
      var policy =
          new AccountHostingBillingPolicyRepository.Policy("price_exact", 1, 1, 2400, "usd");
      var base = invoice("in_exact", "pi_exact", 2400, "usd");
      invoice =
          new AccountHostingFirstInvoicePayment(
              base.subscriptionId(),
              base.creationRequestId(),
              base.tenantId(),
              base.ownerAccountId(),
              base.paymentInstrumentId(),
              base.instrumentVersion(),
              base.providerSubscriptionId(),
              base.providerCustomerId(),
              base.providerPaymentMethodId(),
              base.invoiceId(),
              base.paymentIntentId(),
              base.amount(),
              base.currency(),
              base.quoteDigest(),
              base.providerPriceId(),
              base.providerQuantity(),
              base.billingPolicyVersion(),
              policy.digest(),
              false,
              base.capturedAt(),
              invoiceExpiresAt);
      Record signedSuccess = mock(Record.class);
      when(signedSuccess.get(0, Boolean.class)).thenAnswer(ignored -> signedSuccessRetained);
      when(dsl.fetchSingle(
              "SELECT account_first_invoice_signed_success_retained(?, ?)",
              invoice.paymentIntentId(),
              invoice.livemode()))
          .thenReturn(signedSuccess);
      repository = spy(new AccountHostingFirstInvoicePaymentRepository(dsl, intents, clock));
      when(clock.instant()).thenReturn(NOW);
      doReturn(invoice)
          .when(repository)
          .requireOwner(invoice.subscriptionId(), invoice.ownerAccountId());
      var instrument = mock(Record.class);
      var creation = mock(AccountSubscriptionCreationRecord.class);
      var quote = mock(AccountHostingPlanQuote.class);
      when(quote.providerPriceId()).thenReturn("price_exact");
      when(quote.providerQuantity()).thenReturn(1L);
      when(quote.digest()).thenReturn(invoice.quoteDigest());
      when(creation.planQuote()).thenReturn(quote);
      when(creation.subscriptionProvisioningRequestId()).thenReturn(provisioningOperationId);
      when(intents.findCreation(invoice.creationRequestId())).thenReturn(Optional.of(creation));
      when(evidence.accountId()).thenReturn(invoice.ownerAccountId());
      when(evidence.evidenceId()).thenReturn(evidenceId);
      when(evidence.purpose()).thenReturn(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
      when(evidence.creationOperationId()).thenReturn(authorizationId);
      when(evidence.billingContext())
          .thenReturn(
              new AccountRecentReauthenticationEvidence.BillingContext(
                  invoice.ownerAccountId(),
                  invoice.subscriptionId(),
                  originalId,
                  invoice.digest(),
                  3L,
                  invoice.expiresAt(),
                  authorizationId,
                  1L,
                  AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose
                      .FOLLOWUP_RENEWAL));
      when(evidence.issuedAt()).thenReturn(NOW);
      when(evidence.recentAgeSeconds()).thenReturn(120L);
      when(evidence.maxClockSkewSeconds()).thenReturn(5L);
      Record original =
          row(
              Map.of(
                  "request_id",
                  originalId,
                  "subscription_id",
                  invoice.subscriptionId(),
                  "account_uuid",
                  invoice.ownerAccountId(),
                  "tuple_digest",
                  invoice.digest(),
                  "expected_row_version",
                  3L,
                  "provider_idempotency_id",
                  providerId,
                  "lifecycle_request_id",
                  lifecycleId));
      Record commercial =
          row(
              Map.of(
                  "provider_price_id",
                  "price_exact",
                  "policy_version",
                  1L,
                  "quantity",
                  1L,
                  "amount",
                  2400L,
                  "currency",
                  "usd"));
      when(dsl.fetchOne(anyString(), any(Object[].class)))
          .thenAnswer(call -> {
            String sql = call.getArgument(0);
            Object[] values = (Object[]) call.getRawArguments()[1];
            if (sql.equals(AccountHostingFirstInvoicePaymentRepository.AWAITING_PAYMENT_SQL)) {
              return row(
                  Map.of(
                      "status",
                      "provisioning",
                      "phase",
                      "AWAITING_PAYMENT",
                      "row_version",
                      currentRowVersion,
                      "provider_subscription_id",
                      invoice.providerSubscriptionId()));
            }
            if (sql.equals(
                AccountHostingFirstInvoicePaymentRepository.CURRENT_RESERVED_INSTRUMENT_SQL)) {
              assertThat(values)
                  .containsExactly(
                      invoice.ownerAccountId(),
                      invoice.paymentInstrumentId(),
                      invoice.instrumentVersion(),
                      invoice.providerCustomerId(),
                      invoice.providerPaymentMethodId());
              return reservedInstrumentCurrent ? instrument : null;
            }
            if (sql.contains("account_hosting_billing_policy_current")) return commercial;
            // A normal pending checkout has a confirmation, but no signed success.
            if (sql.contains("JOIN subscription_first_invoice_success_evidence")) {
              assertThat(values).containsExactly(invoice.subscriptionId());
              return null;
            }
            if (sql.contains("FROM subscription_first_invoice_confirmations"))
              return originalConfirmationPresent ? original : null;
            if (sql.contains("subscription_first_invoice_operation_fences")) {
              return operationFencePresent
                  ? row(
                      Map.of(
                          "request_id", originalId,
                          "subscription_id", invoice.subscriptionId(),
                          "account_uuid", invoice.ownerAccountId(),
                          "expected_row_version", 3L,
                          "tuple_digest", invoice.digest(),
                          "invoice_expires_at", invoice.expiresAt().atOffset(ZoneOffset.UTC)))
                  : null;
            }
            if (sql.contains("INSERT INTO subscription_first_invoice_command_claims")) {
              assertThat(sql.replaceAll("\\s+", " "))
                  .contains(
                      "claimed_at, transport_budget_millis",
                      "WITH claim_time AS MATERIALIZED (SELECT clock_timestamp() AS claimed_at)",
                      "SELECT ?, ?, ?, claim_time.claimed_at, ?",
                      "FROM claim_time",
                      "claim_time.claimed_at + (?::bigint * interval '1 millisecond')",
                      "< LEAST(?::timestamptz, ?::timestamptz)",
                      "ON CONFLICT (request_id) DO NOTHING");
              assertThat(values[0]).isEqualTo(originalId);
              assertThat(values[1]).isEqualTo(invoice.subscriptionId());
              assertThat(values[2]).isEqualTo(authorizationId);
              assertThat(values[3]).isEqualTo(COMMAND_BUDGET.toMillis());
              assertThat(values[4]).isEqualTo(values[3]);
              Instant validUntil = ((OffsetDateTime) values[5]).toInstant();
              Instant bearerExpiry = ((OffsetDateTime) values[6]).toInstant();
              Instant earliest = validUntil.isBefore(bearerExpiry) ? validUntil : bearerExpiry;
              boolean inserted =
                  !commandClaimed
                      && databaseClaimTime.plusMillis((Long) values[4]).isBefore(earliest);
              if (inserted) commandClaimed = true;
              return row(
                  Map.of(
                      "claimed_at",
                      databaseClaimTime.atOffset(ZoneOffset.UTC),
                      "inserted",
                      inserted));
            }
            if (sql.contains("FROM subscription_first_invoice_command_claims")) {
              assertThat(sql)
                  .contains(
                      "WITH sampled AS MATERIALIZED (SELECT clock_timestamp() AS observed_at)")
                  .contains("created_transaction_id <> txid_current()")
                  .contains("transport_budget_millis = ?");
              OffsetDateTime validUntil =
                  authorizations.get(authorizationId).get("valid_until", OffsetDateTime.class);
              assertThat(values)
                  .containsExactly(
                      COMMAND_BUDGET.toMillis(),
                      validUntil,
                      originalId,
                      invoice.subscriptionId(),
                      authorizationId,
                      COMMAND_BUDGET.toMillis());
              return commandClaimed
                  ? row(
                      Map.of(
                          "observed_at", databaseClaimTime.atOffset(ZoneOffset.UTC),
                          "transport_available",
                              databaseClaimTime
                                  .plus(COMMAND_BUDGET)
                                  .isBefore(validUntil.toInstant())))
                  : null;
            }
            if (sql.contains("COALESCE(MAX")) return row(Map.of("version", latestVersion));
            if (sql.contains("FROM subscription_first_invoice_authorizations"))
              return authorizations.get(values[0]);
            throw new AssertionError(sql);
          });
      Record transaction = row(Map.of("id", 100L));
      when(dsl.fetchOne("SELECT txid_current() AS id")).thenReturn(transaction);
      doAnswer(
              call -> {
                String sql = call.getArgument(0);
                Object[] values = (Object[]) call.getRawArguments()[1];
                if (sql.startsWith("INSERT INTO subscription_first_invoice_authorizations")) {
                  authorizations.put(
                      (UUID) values[0],
                      row(
                          Map.of(
                              "authorization_request_id",
                              values[0],
                              "request_id",
                              values[1],
                              "subscription_id",
                              values[2],
                              "authorization_version",
                              values[3],
                              "reauthentication_evidence_id",
                              values[4],
                              "consented_at",
                              values[5],
                              "valid_until",
                              values[6],
                              "created_transaction_id",
                              99L)));
                  latestVersion = (Long) values[3];
                  return 1;
                }
                throw new AssertionError(sql);
              })
          .when(dsl)
          .execute(anyString(), any(Object[].class));
    }

    AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch renew() {
      return repository.renewAuthorization(
          invoice.ownerAccountId(),
          originalId,
          authorizationId,
          invoice.subscriptionId(),
          3,
          1,
          invoice.digest(),
          evidence);
    }

    void seedAuthorization(UUID requestId, long version, Instant validUntil) {
      authorizations.put(
          requestId,
          row(
              Map.of(
                  "authorization_request_id",
                  requestId,
                  "request_id",
                  originalId,
                  "subscription_id",
                  invoice.subscriptionId(),
                  "authorization_version",
                  version,
                  "reauthentication_evidence_id",
                  UUID.randomUUID(),
                  "consented_at",
                  OffsetDateTime.ofInstant(NOW.minusSeconds(115), ZoneOffset.UTC),
                  "valid_until",
                  OffsetDateTime.ofInstant(validUntil, ZoneOffset.UTC),
                  "created_transaction_id",
                  98L)));
      latestVersion = version;
    }
  }

  @SuppressWarnings("unchecked")
  private static Record row(Map<String, Object> values) {
    Record row = mock(Record.class);
    when(row.get(anyString(), any(Class.class)))
        .thenAnswer(call -> values.get(call.getArgument(0)));
    when(row.get(anyString())).thenAnswer(call -> values.get(call.getArgument(0)));
    return row;
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      long policyAmount,
      String policyCurrency) {
    var policy =
        new AccountHostingBillingPolicyRepository.Policy(
            "price_exact", 1, 1, policyAmount, policyCurrency);
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        UUID.fromString("d4bc0143-4bf9-48ac-86a7-88f422146cfa"),
        policy.digest(),
        Instant.parse("2026-11-07T23:00:00Z"));
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice, String intent, long amount, String currency) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        UUID.fromString("d4bc0143-4bf9-48ac-86a7-88f422146cfa"),
        "sha256:" + "b".repeat(64),
        Instant.parse("2026-11-07T23:00:00Z"));
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      UUID instrument,
      String billingPolicyDigest,
      Instant expiresAt) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        instrument,
        billingPolicyDigest,
        Instant.parse("2026-11-07T00:00:00Z"),
        expiresAt);
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      UUID instrument,
      String billingPolicyDigest,
      Instant capturedAt,
      Instant expiresAt) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        instrument,
        billingPolicyDigest,
        capturedAt,
        expiresAt,
        "pm_exact");
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      UUID instrument,
      String billingPolicyDigest,
      Instant capturedAt,
      Instant expiresAt,
      String providerPaymentMethodId) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        instrument,
        billingPolicyDigest,
        capturedAt,
        expiresAt,
        providerPaymentMethodId,
        1);
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      UUID instrument,
      String billingPolicyDigest,
      Instant capturedAt,
      Instant expiresAt,
      String providerPaymentMethodId,
      long billingPolicyVersion) {
    return new AccountHostingFirstInvoicePayment(
        UUID.fromString("d4bc0143-4bf9-48ac-86a7-88f422146cfa"),
        UUID.fromString("8ea707d6-b84d-4b7b-81eb-cfcbf3d76a65"),
        UUID.fromString("e02a299e-b77e-4bde-8491-2e60de95227e"),
        UUID.fromString("663ee9c1-e081-46ad-aea1-3e0d3d1669d9"),
        instrument,
        1,
        "sub_exact",
        "cus_exact",
        providerPaymentMethodId,
        invoice,
        intent,
        amount,
        currency,
        "sha256:" + "a".repeat(64),
        "price_exact",
        1,
        billingPolicyVersion,
        billingPolicyDigest,
        false,
        capturedAt,
        expiresAt);
  }
}
