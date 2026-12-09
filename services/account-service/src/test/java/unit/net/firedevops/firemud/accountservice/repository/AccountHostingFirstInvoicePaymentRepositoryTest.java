package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreateRequest.OwnerFence;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationPolicy;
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
  void immutableDigestBindsExistingProviderInvoiceIntentInstrumentPolicyAndExpiry() {
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    assertThat(invoice.digest()).isEqualTo(invoice("in_exact", "pi_exact", 2400, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_other", "pi_exact", 2400, "usd").digest());
    assertThat(invoice.digest())
        .isNotEqualTo(invoice("in_exact", "pi_other", 2400, "usd").digest());
    String policyDigest = invoice.billingPolicyDigest();
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2500,
                    "usd",
                    "pm_exact",
                    1,
                    invoice.expiresAt(),
                    policyDigest)
                .digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "eur",
                    "pm_exact",
                    1,
                    invoice.expiresAt(),
                    policyDigest)
                .digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    "pm_other",
                    1,
                    invoice.expiresAt(),
                    policyDigest)
                .digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    "pm_exact",
                    2,
                    invoice.expiresAt(),
                    policyDigest)
                .digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    "pm_exact",
                    1,
                    invoice.expiresAt(),
                    "sha256:" + "b".repeat(64))
                .digest());
    assertThat(invoice.digest())
        .isNotEqualTo(
            invoice(
                    "in_exact",
                    "pi_exact",
                    2400,
                    "usd",
                    "pm_exact",
                    1,
                    invoice.expiresAt().plusSeconds(1),
                    policyDigest)
                .digest());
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
    when(event.rawPayload()).thenReturn("{\"data\":{\"object\":{\"id\":\"" + intentId + "\"}}}");

    assertThat(payments.candidateForSignedEvent(event)).isEmpty();
    assertThatThrownBy(() -> payments.retainSignedSuccess(event, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
  }

  @Test
  void verifiedNonSuccessEventHasNoFirstInvoiceCandidateAndCannotRetainSuccess() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var event = mock(VerifiedEvent.class);
    when(event.eventType()).thenReturn("invoice.paid");

    assertThat(payments.candidateForSignedEvent(event)).isEmpty();
    assertThatThrownBy(() -> payments.retainSignedSuccess(event, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
  }

  @Test
  void signedSuccessLookupSelectsOnlyTheExactRetainedFirstInvoiceIntent() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
    var repository = spy(payments);
    doReturn(invoice).when(repository).find(invoice.subscriptionId());
    UUID confirmationRequestId = UUID.randomUUID();
    UUID lifecycleRequestId = UUID.randomUUID();
    var confirmation =
        row(
            Map.of(
                "request_id", confirmationRequestId,
                "subscription_id", invoice.subscriptionId(),
                "account_uuid", invoice.ownerAccountId(),
                "tuple_digest", invoice.digest(),
                "expected_row_version", 3L,
                "provider_idempotency_id", UUID.randomUUID(),
                "lifecycle_request_id", lifecycleRequestId,
                "reauthentication_evidence_id", UUID.randomUUID(),
                "consented_at", java.time.OffsetDateTime.parse("2026-11-07T00:00:00Z"),
                "valid_until", java.time.OffsetDateTime.parse("2026-11-07T00:02:00Z")));
    List<String> boundIntentIds = new ArrayList<>();
    when(dsl.fetchOne(anyString(), any(Object[].class)))
        .thenAnswer(call -> {
          String sql = call.getArgument(0);
          Object[] values = (Object[]) call.getRawArguments()[1];
          assertThat(sql).contains("i.payment_intent_id = ?");
          assertThat(values).hasSize(1);
          String boundIntentId = (String) values[0];
          boundIntentIds.add(boundIntentId);
          return "pi_exact".equals(boundIntentId) ? confirmation : null;
        });
    var event = signedPaymentIntentEvent("pi_exact");

    var exactCandidate = repository.candidateForSignedEvent(event);
    assertThat(exactCandidate).isPresent();
    assertThat(exactCandidate.orElseThrow().requestId()).isEqualTo(confirmationRequestId);
    assertThat(exactCandidate.orElseThrow().lifecycleRequestId()).isEqualTo(lifecycleRequestId);
    var renewalCandidate =
        repository.candidateForSignedEvent(signedPaymentIntentEvent("pi_renewal"));
    assertThat(renewalCandidate).isEmpty();
    var unrelatedCandidate =
        repository.candidateForSignedEvent(signedPaymentIntentEvent("pi_unrelated"));
    assertThat(unrelatedCandidate).isEmpty();
    assertThat(boundIntentIds).containsExactly("pi_exact", "pi_renewal", "pi_unrelated");
  }

  private static VerifiedEvent signedPaymentIntentEvent(String intentId) {
    var event = mock(VerifiedEvent.class);
    when(event.eventType()).thenReturn("payment_intent.succeeded");
    when(event.rawPayload())
        .thenReturn(
            "{\"data\":{\"object\":{\"object\":\"payment_intent\",\"id\":\""
                + intentId
                + "\",\"status\":\"succeeded\",\"customer\":\"cus_exact\","
                + "\"payment_method\":\"pm_exact\",\"amount\":2400,\"amount_received\":2400,"
                + "\"currency\":\"usd\",\"livemode\":false}}}");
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
    var now = Instant.parse("2026-11-07T00:01:00.123456789Z");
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
      OffsetDateTime claimExpiry = claim.expiresAt().atOffset(ZoneOffset.UTC);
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
      verify(dsl)
          .execute(
              startsWith("UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT'"),
              eq(invoice.creationRequestId()),
              eq(attemptId),
              eq(claimExpiry));
    } else {
      assertThatThrownBy(() -> repository.retainAwaitingPayment(dispatch, "sub_exact", observation))
          .isInstanceOf(FenceRejectedException.class);
      verify(dsl, never()).execute(anyString(), any(Object[].class));
    }
  }

  @Test
  void retainedCheckoutCustodyRemainsReadableAfterWalletVersionStopsPayment() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    var invoice = invoice("in_exact", "pi_exact", 2400, "usd");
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

  @Test
  void freshBillingProofRequiresTheOriginalReservedInstrument() {
    var f = new RenewalFixture();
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

    f.repository.requireReauthenticationEligible(f.invoice, f.invoice.ownerAccountId());
    verify(f.dsl).fetchSingle("SELECT clock_timestamp()");

    f.reservedInstrumentCurrent = false;
    assertThatThrownBy(() ->
            f.repository.requireReauthenticationEligible(f.invoice, f.invoice.ownerAccountId()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
    assertThat(f.repository.requireOwner(f.invoice.subscriptionId(), f.invoice.ownerAccountId()))
        .isEqualTo(f.invoice);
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
    f.bearerExpiresAtExpected = bearerExpiresAt;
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

  @Test
  void renewalWithoutOriginalConfirmationReturnsOwnerEvidenceRefusal() {
    var f = new RenewalFixture();
    f.originalConfirmationPresent = false;

    assertThatThrownBy(f::renew)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact current first-invoice owner/payment evidence refused");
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
    assertThat(f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, TEST_BEARER_EXPIRY))
        .isNotNull();
  }

  @Test
  void finalAuthorizationRequiresBearerHeadroomWithoutReleasingTheOriginalClaim() {
    var f = new RenewalFixture();
    var actor = f.invoice.ownerAccountId();
    var dispatch = f.repository.readDispatch(f.renew(), actor);
    Instant bearerExpiry = RenewalFixture.NOW.plusSeconds(30);
    var claim = f.repository.claimCommand(dispatch, actor, COMMAND_BUDGET, bearerExpiry);
    assertThat(claim.takePermission(dispatch)).isTrue();
    f.bearerExpiresAtExpected = bearerExpiry;
    Instant cutoff = bearerExpiry.minus(COMMAND_BUDGET);

    f.databaseClaimTime = cutoff.minusMillis(1);
    f.repository.authorizeClaimedDispatch(
        dispatch, claim, actor, f.evidence, COMMAND_BUDGET, bearerExpiry);
    f.databaseClaimTime = cutoff;
    assertThatThrownBy(() ->
            f.repository.authorizeClaimedDispatch(
                dispatch, claim, actor, f.evidence, COMMAND_BUDGET, bearerExpiry))
        .isInstanceOf(
            AccountHostingFirstInvoicePaymentRepository.InsufficientDispatchBudgetException.class);
    assertThat(f.commandClaimed).isTrue();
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
    assertThatThrownBy(() ->
            f.repository.renewAuthorization(
                f.invoice.ownerAccountId(),
                f.originalId,
                f.authorizationId,
                f.invoice.subscriptionId(),
                4,
                1,
                f.invoice.digest(),
                f.evidence))
        .isInstanceOf(IllegalStateException.class);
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
    assertThatThrownBy(f::renew).isInstanceOf(IllegalStateException.class);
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
    final AccountHostingFirstInvoicePayment invoice;
    final AccountHostingFirstInvoicePaymentRepository repository;
    long latestVersion = 1;
    boolean commandClaimed;
    boolean originalConfirmationPresent = true;
    boolean reservedInstrumentCurrent = true;
    Instant databaseClaimTime = NOW;
    Instant bearerExpiresAtExpected;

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
      repository = spy(new AccountHostingFirstInvoicePaymentRepository(dsl, intents, clock));
      when(clock.instant()).thenReturn(NOW);
      doReturn(invoice)
          .when(repository)
          .requireOwner(invoice.subscriptionId(), invoice.ownerAccountId());
      var instrument = mock(Record.class);
      doNothing().when(repository).requireAwaitingPayment(invoice, 3);
      doNothing().when(repository).requireAwaitingPayment(invoice, 4);
      var creation = mock(AccountSubscriptionCreationRecord.class);
      var quote = mock(AccountHostingPlanQuote.class);
      when(quote.providerPriceId()).thenReturn("price_exact");
      when(quote.providerQuantity()).thenReturn(1L);
      when(quote.digest()).thenReturn(invoice.quoteDigest());
      when(creation.planQuote()).thenReturn(quote);
      when(intents.findCreation(invoice.creationRequestId())).thenReturn(Optional.of(creation));
      when(evidence.accountId()).thenReturn(invoice.ownerAccountId());
      when(evidence.evidenceId()).thenReturn(evidenceId);
      when(evidence.purpose()).thenReturn(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
      when(evidence.creationOperationId()).thenReturn(authorizationId);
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
            if (sql.contains("FROM subscription_first_invoice_command_claims")) {
              assertThat(sql)
                  .contains("created_transaction_id <> txid_current()")
                  .contains(
                      "clock_timestamp() + (?::bigint * interval '1 millisecond')",
                      "< LEAST(?::timestamptz, ?::timestamptz)");
              assertThat(values)
                  .containsExactly(
                      COMMAND_BUDGET.toMillis(),
                      authorizations.get(authorizationId).get("valid_until", OffsetDateTime.class),
                      bearerExpiresAtExpected.atOffset(ZoneOffset.UTC),
                      originalId,
                      invoice.subscriptionId(),
                      authorizationId);
              Instant validUntil = ((OffsetDateTime) values[1]).toInstant();
              Instant bearerExpiry = ((OffsetDateTime) values[2]).toInstant();
              Instant cutoff = validUntil.isBefore(bearerExpiry) ? validUntil : bearerExpiry;
              return commandClaimed
                  ? row(
                      Map.of(
                          "transport_time_available",
                          databaseClaimTime.plus(COMMAND_BUDGET).isBefore(cutoff)))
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
                if (sql.contains("INSERT INTO subscription_first_invoice_command_claims")) {
                  assertThat(sql)
                      .contains(
                          "WITH claim_time AS MATERIALIZED (SELECT clock_timestamp() AS claimed_at)",
                          "SELECT ?, ?, ?, claim_time.claimed_at",
                          "FROM claim_time",
                          "claim_time.claimed_at + (?::bigint * interval '1 millisecond')",
                          "< LEAST(?::timestamptz, ?::timestamptz)",
                          "ON CONFLICT (request_id) DO NOTHING");
                  assertThat(values[0]).isEqualTo(originalId);
                  assertThat(values[1]).isEqualTo(invoice.subscriptionId());
                  assertThat(values[2]).isEqualTo(authorizationId);
                  Instant validUntil = ((OffsetDateTime) values[4]).toInstant();
                  Instant bearerExpiry = ((OffsetDateTime) values[5]).toInstant();
                  Instant earliest = validUntil.isBefore(bearerExpiry) ? validUntil : bearerExpiry;
                  if (commandClaimed
                      || !databaseClaimTime.plusMillis((Long) values[3]).isBefore(earliest))
                    return 0;
                  commandClaimed = true;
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
      String invoice, String intent, long amount, String currency) {
    return invoice(
        invoice, intent, amount, currency, "pm_exact", 1, Instant.parse("2026-11-07T23:00:00Z"));
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      long policyAmount,
      String policyCurrency) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        "pm_exact",
        1,
        Instant.parse("2026-11-07T23:00:00Z"),
        policyAmount,
        policyCurrency);
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      String paymentMethod,
      long billingPolicyVersion,
      Instant expiresAt) {
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        paymentMethod,
        billingPolicyVersion,
        expiresAt,
        amount,
        currency);
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      String paymentMethod,
      long billingPolicyVersion,
      Instant expiresAt,
      long policyAmount,
      String policyCurrency) {
    var policy =
        new AccountHostingBillingPolicyRepository.Policy(
            "price_exact", billingPolicyVersion, 1, policyAmount, policyCurrency);
    return invoice(
        invoice,
        intent,
        amount,
        currency,
        paymentMethod,
        billingPolicyVersion,
        expiresAt,
        policy.digest());
  }

  private static AccountHostingFirstInvoicePayment invoice(
      String invoice,
      String intent,
      long amount,
      String currency,
      String paymentMethod,
      long billingPolicyVersion,
      Instant expiresAt,
      String billingPolicyDigest) {
    return new AccountHostingFirstInvoicePayment(
        UUID.fromString("d4bc0143-4bf9-48ac-86a7-88f422146cfa"),
        UUID.fromString("8ea707d6-b84d-4b7b-81eb-cfcbf3d76a65"),
        UUID.fromString("e02a299e-b77e-4bde-8491-2e60de95227e"),
        UUID.fromString("663ee9c1-e081-46ad-aea1-3e0d3d1669d9"),
        UUID.fromString("c354a057-e35a-4a11-a811-bb5f8db00da0"),
        1,
        "sub_exact",
        "cus_exact",
        paymentMethod,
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
        Instant.parse("2026-11-07T00:00:00Z"),
        expiresAt);
  }
}
