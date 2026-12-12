package net.firedevops.firemud.accountservice.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stripe.model.StripeObject;
import com.stripe.net.ApiMode;
import com.stripe.net.ApiResource.RequestMethod;
import com.stripe.net.BaseAddress;
import com.stripe.net.RequestOptions;
import com.stripe.net.StripeResponseGetter;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ExpectedBinding;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.OperationType;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimBearerBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimTransportBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.CommandClaim;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingPlanQuote;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreationRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Actual SDK parsing and confirmation through controlled transport, not a live Stripe charge. */
class StripeHostingFirstInvoicePaymentClientTest {
  private static final Instant NOW = Instant.parse("2026-11-07T00:00:00Z");
  private static final Instant BEARER_EXPIRES_AT = NOW.plusSeconds(240);
  private static final UUID KEY = UUID.randomUUID();
  private static final AccountHostingFirstInvoicePayment INVOICE =
      new AccountHostingFirstInvoicePayment(
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          1,
          "sub_exact",
          "cus_exact",
          "pm_exact",
          "in_exact",
          "pi_exact",
          2400,
          "usd",
          "sha256:" + "a".repeat(64),
          "price_exact",
          1,
          1,
          "sha256:" + "b".repeat(64),
          false,
          NOW.minusSeconds(1),
          NOW.plusSeconds(1000));

  @AfterEach
  void clearTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @ParameterizedTest
  @MethodSource("invalidSubscriptionCreationTimes")
  void invalidSubscriptionCreationTimeReturnsTypedRefusalBeforeInvoiceRead(Long created) {
    var binding = initialBinding();
    var transport = new Transport(subscription(binding, created));

    assertThatThrownBy(() -> client(transport).capture(provisioningDispatch(binding), "sub_exact"))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(transport.paths).containsExactly("/v1/subscriptions/sub_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET);
  }

  static Stream<Long> invalidSubscriptionCreationTimes() {
    return Stream.of(
        null,
        Long.MIN_VALUE,
        Long.MAX_VALUE,
        Instant.MAX.getEpochSecond(),
        NOW.plusSeconds(2).getEpochSecond());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "subscription_update"})
  void captureRequiresExactTypedCorrelationBeforeInvoiceRead(String operationType) {
    var binding = initialBinding();
    var response = subscription(binding, NOW.minusSeconds(60).getEpochSecond());
    var invalidResponse =
        operationType.isEmpty()
            ? response.replace("\"firemud_metadata_schema_version\":\"1\",", "")
            : response.replace("subscription_provisioning", operationType);
    var transport = new Transport(invalidResponse);

    assertThatThrownBy(() -> client(transport).capture(provisioningDispatch(binding), "sub_exact"))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(transport.paths).containsExactly("/v1/subscriptions/sub_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET);
  }

  @Test
  void validSubscriptionCreationTimeSetsOriginalTwentyThreeHourExpiry() throws Exception {
    var binding = initialBinding();
    var created = NOW.minusSeconds(60);
    var transport =
        new Transport(
            subscription(binding, created.getEpochSecond()), invoice("requires_confirmation"));
    var dispatch = provisioningDispatch(binding);

    var observation = client(transport).capture(dispatch, "sub_exact");

    assertThat(observation.expiresAt()).isEqualTo(created.plus(Duration.ofHours(23)));
    assertThat(transport.paths)
        .containsExactly("/v1/subscriptions/sub_exact", "/v1/invoices/in_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void exactExistingIntentIsConfirmedOnlyAfterReadWithRetainedKeyAndSelectedMethod()
      throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            intent("requires_action"));
    var winner = claim();
    var response =
        client(transport)
            .confirm(
                dispatch(),
                () -> {
                  assertThat(transport.methods)
                      .containsExactly(RequestMethod.GET, RequestMethod.GET);
                  assertThat(transport.paths)
                      .containsExactly("/v1/invoices/in_exact", "/v1/payment_intents/pi_exact");
                  return winner;
                },
                claim -> {
                  assertThat(claim).isSameAs(winner);
                  assertThat(transport.methods)
                      .containsExactly(RequestMethod.GET, RequestMethod.GET);
                  return BEARER_EXPIRES_AT;
                });
    assertThat(response.status()).isEqualTo("requires_action");
    assertThat(response.clientSecret()).isEqualTo("pi_exact_secret_controlled");
    assertThat(response.toString()).doesNotContain("secret_controlled");
    assertThat(transport.paths)
        .containsExactly(
            "/v1/invoices/in_exact",
            "/v1/payment_intents/pi_exact",
            "/v1/payment_intents/pi_exact/confirm");
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
    assertThat(transport.methods.stream().filter(RequestMethod.GET::equals).count()).isEqualTo(2);
    assertThat(transport.params.get(2))
        .containsEntry("amount_to_confirm", INVOICE.amount())
        .containsEntry("payment_method", "pm_exact")
        .containsEntry("use_stripe_sdk", true);
    assertThat(transport.options.get(2).getIdempotencyKey()).isEqualTo(KEY.toString());
    assertThat(transport.options)
        .allSatisfy(options -> assertThat(options.getMaxNetworkRetries()).isZero());
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, 120L, 240L})
  void bindingRefusalAfterConfirmGivesPrecedenceOnlyToAnElapsedBearer(long elapsedSeconds) {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            intent("requires_action").replace("\"amount\":2400", "\"amount\":2500"));
    Instant observedAt = NOW.plusSeconds(elapsedSeconds);
    transport.afterProviderResponse = () -> when(clock.instant()).thenReturn(observedAt);

    var assertion =
        assertThatThrownBy(() ->
            client(transport, clock)
                .confirm(
                    dispatch(),
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    ignored -> BEARER_EXPIRES_AT));
    if (!observedAt.isBefore(BEARER_EXPIRES_AT)) {
      assertion
          .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderResultExpired.class)
          .hasCauseExactlyInstanceOf(
              StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    } else {
      assertion.isExactlyInstanceOf(
          StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    }
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
  }

  @Test
  void actionResponseArrivingAtConsentExpiryDoesNotReturnHandoff() {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            intent("requires_action"));
    transport.afterProviderResponse = () -> when(clock.instant()).thenReturn(NOW.plusSeconds(120));

    assertThatThrownBy(() ->
            client(transport, clock)
                .confirm(
                    dispatch(),
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    ignored -> BEARER_EXPIRES_AT))
        .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderResultExpired.class);
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
    assertThat(transport.methods.stream().filter(RequestMethod.POST::equals).count()).isOne();
  }

  @ParameterizedTest
  @ValueSource(strings = {"requires_action", "processing", "succeeded"})
  void exactReadOnlyResultElapsedAtBillingCutoff(String status) {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport = new Transport(invoice("requires_confirmation"), intent(status));
    transport.afterIntentRead = () -> when(clock.instant()).thenReturn(NOW.plusSeconds(120));
    var dispatch = dispatch();
    assertThatThrownBy(() ->
            client(transport, clock)
                .confirm(
                    dispatch,
                    () -> {
                      throw new AssertionError("Read-only result must not claim a command");
                    },
                    ignored -> BEARER_EXPIRES_AT))
        .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderResultExpired.class);
    verify(dispatch, never()).takeInitialCommandPermission();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void checkoutCaptureRequiresAttachedMethodAndIntentStatus() throws Exception {
    var binding =
        new ExpectedBinding(
            "sub_exact",
            INVOICE.subscriptionId(),
            "cus_exact",
            "pm_exact",
            "price_exact",
            1,
            OperationType.SUBSCRIPTION_PROVISIONING,
            INVOICE.creationRequestId(),
            false);
    var dispatch = provisioningDispatch(binding);
    String subscription = subscription(binding, NOW.getEpochSecond());
    var transport = new Transport(subscription, invoice("requires_confirmation"));
    var observation = client(transport).capture(dispatch, "sub_exact");
    assertThat(observation.paymentIntentId()).isEqualTo("pi_exact");
    assertThat(observation.providerPaymentMethodId()).isEqualTo("pm_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    assertThat(transport.methods.stream().filter(RequestMethod.GET::equals).count()).isEqualTo(2);

    var missingMethod = new Transport(subscription, unassigned(invoice("requires_payment_method")));
    assertThatThrownBy(() -> client(missingMethod).capture(dispatch, "sub_exact"))
        .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(missingMethod.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);

    var wrongDefault = new Transport(subscription.replace("pm_exact", "pm_other"));
    assertThatThrownBy(() -> client(wrongDefault).capture(dispatch, "sub_exact"))
        .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(wrongDefault.methods).containsExactly(RequestMethod.GET);

    String incompleteIntent =
        invoice("requires_confirmation").replace(",\"status\":\"requires_confirmation\"", "");
    var missingStatus = new Transport(subscription, incompleteIntent);
    assertThatThrownBy(() -> client(missingStatus).capture(dispatch, "sub_exact"))
        .isExactlyInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(missingStatus.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void attachedSavedMethodUsesOriginalOneShotConfirmation() throws Exception {
    String unpaidInvoice = invoice("requires_confirmation");
    String unpaidIntent = intent("requires_confirmation");
    var transport = new Transport(unpaidInvoice, unpaidIntent, intent("requires_action"));
    var dispatch = dispatch();
    var provider = client(transport);
    assertThat(
            provider
                .confirm(
                    dispatch,
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    ignored -> BEARER_EXPIRES_AT)
                .status())
        .isEqualTo("requires_action");
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
    assertThat(transport.params.get(2))
        .containsEntry("amount_to_confirm", INVOICE.amount())
        .containsEntry("payment_method", "pm_exact");
    assertThat(transport.options.get(2).getIdempotencyKey()).isEqualTo(KEY.toString());
  }

  @Test
  void unassignedIntentHoldsEvenWithCurrentPermissionAndExactSubscription() throws Exception {
    String unpaidInvoice = unassigned(invoice("requires_payment_method"));
    String unpaidIntent = unassigned(intent("requires_payment_method"));
    UUID provisioningOperationId = UUID.randomUUID();
    String exactSubscription =
        subscription(
            new ExpectedBinding(
                "sub_exact",
                INVOICE.subscriptionId(),
                "cus_exact",
                "pm_exact",
                "price_exact",
                1,
                OperationType.SUBSCRIPTION_PROVISIONING,
                provisioningOperationId,
                false),
            NOW.minusSeconds(60).getEpochSecond());
    var transport = new Transport(unpaidInvoice, unpaidIntent, exactSubscription);
    var original = dispatch();
    when(original.provisioningOperationId()).thenReturn(provisioningOperationId);
    var handoff =
        client(transport)
            .confirm(
                original,
                () -> {
                  throw new AssertionError("Unassigned intent must not consume a claim");
                },
                ignored -> {
                  throw new AssertionError("Unassigned intent must not authorize dispatch");
                });
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    verify(original, never()).takeInitialCommandPermission();
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.GET);
    var changedBinding =
        new Transport(
            unpaidInvoice, unpaidIntent, exactSubscription.replace("pm_exact", "pm_other"));
    var refused = dispatch();
    when(refused.provisioningOperationId()).thenReturn(provisioningOperationId);
    assertThatThrownBy(
            () -> client(changedBinding).confirm(refused, () -> null, ignored -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    assertThat(changedBinding.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.GET);
  }

  @ParameterizedTest
  @ValueSource(strings = {"requires_confirmation", "requires_action", "processing", "succeeded"})
  void absentMethodInOtherProviderStatesIsNotPreConfirmationEvidence(String status) {
    var transport = new Transport(unassigned(invoice(status)));
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch(),
                    () -> {
                      throw new AssertionError("Unqualified intent cannot claim a command");
                    },
                    ignored -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transport.methods).containsExactly(RequestMethod.GET);
    assertThat(transport.methods.stream().filter(RequestMethod.GET::equals).count()).isOne();
  }

  @Test
  void missingMethodRequiresZeroReceivedNoChargeAndConsistentOriginalReads() {
    String unpaidInvoice = unassigned(invoice("requires_payment_method"));
    String unpaid = unassigned(intent("requires_payment_method"));
    for (String conflicting :
        List.of(
            unpaid.replace("\"amount_received\":0", "\"amount_received\":1"),
            unpaid.replace(
                "\"object\":\"payment_intent\"",
                "\"latest_charge\":\"ch_prior\",\"object\":\"payment_intent\""),
            unpaid.replace("\"pi_exact\"", "\"pi_other\""),
            unpaid.replace("\"cus_exact\"", "\"cus_other\""),
            intent("requires_payment_method"),
            intent("requires_payment_method").replace("pm_exact", "pm_conflict"))) {
      var transport = new Transport(unpaidInvoice, conflicting);
      assertThatThrownBy(() ->
              client(transport)
                  .confirm(
                      dispatch(),
                      () -> {
                        throw new AssertionError("Contradictory intent cannot claim a command");
                      },
                      ignored -> BEARER_EXPIRES_AT))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    }
  }

  @Test
  void missingMethodAllowsOnlyReadOnlyReplayWithExactSubscriptionBinding() throws Exception {
    String unpaidInvoice = unassigned(invoice("requires_payment_method"));
    String unpaidIntent = unassigned(intent("requires_payment_method"));
    var readTransport = new Transport(unpaidInvoice);
    assertThatThrownBy(() -> client(readTransport).observe(INVOICE))
        .isInstanceOf(IllegalStateException.class);
    assertThat(readTransport.methods).containsExactly(RequestMethod.GET);

    UUID provisioningOperationId = UUID.randomUUID();
    assertThat(provisioningOperationId).isNotEqualTo(INVOICE.creationRequestId());
    String exactSubscription =
        subscription(
            new ExpectedBinding(
                "sub_exact",
                INVOICE.subscriptionId(),
                "cus_exact",
                "pm_exact",
                "price_exact",
                1,
                OperationType.SUBSCRIPTION_PROVISIONING,
                provisioningOperationId,
                false),
            NOW.minusSeconds(60).getEpochSecond());
    var recovery = dispatch();
    when(recovery.provisioningOperationId()).thenReturn(provisioningOperationId);
    when(recovery.initialCommandAvailable()).thenReturn(false);
    var recoveryTransport = new Transport(unpaidInvoice, unpaidIntent, exactSubscription);
    var handoff =
        client(recoveryTransport)
            .confirm(
                recovery,
                () -> {
                  throw new AssertionError("Recovery cannot claim");
                },
                ignored -> {
                  throw new AssertionError("Recovery cannot authorize a dispatch");
                });
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(recoveryTransport.paths)
        .containsExactly(
            "/v1/invoices/in_exact", "/v1/payment_intents/pi_exact", "/v1/subscriptions/sub_exact");
    assertThat(recoveryTransport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.GET);

    for (String conflictingSubscription :
        List.of(
            exactSubscription.replace("pm_exact", "pm_other"),
            exactSubscription.replace(
                provisioningOperationId.toString(), INVOICE.creationRequestId().toString()))) {
      var conflicting = new Transport(unpaidInvoice, unpaidIntent, conflictingSubscription);
      assertThatThrownBy(() ->
              client(conflicting)
                  .confirm(
                      recovery,
                      () -> {
                        throw new AssertionError("Recovery cannot claim");
                      },
                      ignored -> {
                        throw new AssertionError("Recovery cannot authorize a dispatch");
                      }))
          .isExactlyInstanceOf(
              StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
      assertThat(conflicting.methods)
          .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.GET);
    }
  }

  @Test
  void providerConfirmationResponseStillRequiresExactReservedMethod() {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            unassigned(intent("requires_action")));
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch(),
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    ignored -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
  }

  @Test
  void signedSuccessReadKeepsExactOpenInvoicePendingThenReturnsPaidEvidence() throws Exception {
    String paid = invoice("succeeded");
    String openWithSucceededIntent =
        paid.replace("\"status\":\"paid\"", "\"status\":\"open\"")
            .replace("\"amount_paid\":2400", "\"amount_paid\":0")
            .replace("\"amount_remaining\":0", "\"amount_remaining\":2400");
    var transport = new Transport(openWithSucceededIntent, invoice("processing"), paid);
    var reader = client(transport);
    assertThat(reader.observeSignedPayment(INVOICE))
        .isEqualTo(StripeHostingFirstInvoicePaymentClient.SignedPaymentRead.Pending.OPEN_INVOICE);
    assertThat(reader.observeSignedPayment(INVOICE))
        .isEqualTo(StripeHostingFirstInvoicePaymentClient.SignedPaymentRead.Pending.OPEN_INVOICE);
    assertThat(reader.observeSignedPayment(INVOICE))
        .isInstanceOfSatisfying(
            StripeHostingFirstInvoicePaymentClient.SignedPaymentRead.Paid.class,
            result -> {
              assertThat(result.observation().invoiceId()).isEqualTo(INVOICE.invoiceId());
              assertThat(result.observation().paymentIntentId())
                  .isEqualTo(INVOICE.paymentIntentId());
              assertThat(result.observation().status()).isEqualTo("succeeded");
            });
    assertThat(transport.paths)
        .containsExactly("/v1/invoices/in_exact", "/v1/invoices/in_exact", "/v1/invoices/in_exact");
    assertThat(transport.methods).containsOnly(RequestMethod.GET);

    assertThatThrownBy(() -> client(new Transport(openWithSucceededIntent)).observe(INVOICE))
        .isInstanceOf(IllegalStateException.class);
    for (String mismatch :
        List.of(
            openWithSucceededIntent.replace("pi_exact", "pi_unrelated"),
            openWithSucceededIntent.replace("\"amount_received\":2400", "\"amount_received\":1"),
            invoice("processing").replace("\"amount_received\":0", "\"amount_received\":1"))) {
      assertThatThrownBy(() -> client(new Transport(mismatch)).observeSignedPayment(INVOICE))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void invoiceLookupSelectsOnlyItsExactFirstInvoiceIntent() throws Exception {
    var transport = new Transport(invoice("requires_confirmation"));

    var observation = client(transport).observe(INVOICE);

    assertThat(observation.paymentIntentId()).isEqualTo("pi_exact");
    assertThat(transport.paths).containsExactly("/v1/invoices/in_exact");
    assertThat(transport.params.getFirst())
        .containsEntry("expand", List.of("payments.data.payment.payment_intent"));

    var renewal = new Transport(invoice("requires_confirmation").replace("pi_exact", "pi_renewal"));
    assertThatThrownBy(() -> client(renewal).observe(INVOICE))
        .isInstanceOf(IllegalStateException.class);
    assertThat(renewal.paths).containsExactly("/v1/invoices/in_exact");
    assertThat(renewal.methods).containsExactly(RequestMethod.GET);
  }

  @ParameterizedTest
  @ValueSource(strings = {"requires_action", "processing", "succeeded"})
  void recoveryOfAlreadyDispatchedIntentNeverConfirmsOrCreatesAnother(String status)
      throws Exception {
    var transport = new Transport(invoice(status), intent(status));
    var spent = dispatch();
    when(spent.initialCommandAvailable()).thenReturn(false);
    when(spent.takeInitialCommandPermission()).thenReturn(false);
    var handoff =
        client(transport)
            .confirm(
                spent,
                () -> {
                  throw new AssertionError("Post-claim recovery cannot claim a command");
                },
                claim -> {
                  throw new AssertionError("Provider recovery must not authorize dispatch");
                });
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    assertThat(transport.methods.stream().filter(RequestMethod.GET::equals).count()).isEqualTo(2);
    assertThat(handoff.status()).isEqualTo(status);
    assertThat(handoff.clientSecret())
        .isEqualTo("requires_action".equals(status) ? "pi_exact_secret_controlled" : null);
  }

  @ParameterizedTest
  @MethodSource("mismatchedProviderTuples")
  void mismatchedProviderTupleCannotReachConfirmation(String needle, String replacement) {
    String response = invoice("requires_confirmation");
    assertThat(response).contains(needle);
    var transport = new Transport(response.replace(needle, replacement));
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch(),
                    () -> {
                      throw new AssertionError(
                          "Mismatched provider evidence must not claim the command");
                    },
                    claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transport.methods).containsExactly(RequestMethod.GET);
  }

  static Stream<Arguments> mismatchedProviderTuples() {
    return Stream.of(
        Arguments.of("pm_exact", "pm_other"),
        Arguments.of(
            "\"id\":\"in_exact\",\"customer\":\"cus_exact\"",
            "\"id\":\"in_exact\",\"customer\":\"cus_other\""),
        Arguments.of(
            "\"id\":\"pi_exact\",\"customer\":\"cus_exact\"",
            "\"id\":\"pi_exact\",\"customer\":\"cus_other\""),
        Arguments.of("usd", "eur"),
        Arguments.of("automatic", "manual"),
        Arguments.of("in_exact", "in_other"),
        Arguments.of("sub_exact", "sub_other"),
        Arguments.of("price_exact", "price_other"));
  }

  @Test
  void lostResponseOrOwnerRetryCannotDispatchASecondConfirmation() throws Exception {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var original = dispatch();
    when(original.takeInitialCommandPermission()).thenReturn(false);
    assertThat(
            client(transport)
                .confirm(
                    original,
                    () -> {
                      throw new AssertionError("Exact replay must not claim the provider command");
                    },
                    claim -> BEARER_EXPIRES_AT)
                .status())
        .isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void nearExpiryExistingConfirmationReturnsNotConfirmedBeforeClaimOrProviderConfirm()
      throws Exception {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var dispatch = dispatch();
    when(dispatch.validUntil()).thenReturn(NOW.plusSeconds(1));

    assertThat(
            client(transport)
                .confirm(
                    dispatch,
                    () -> {
                      throw new AssertionError("Near-expiry confirmation must not claim");
                    },
                    claim -> BEARER_EXPIRES_AT))
        .extracting(StripeHostingFirstInvoicePaymentClient.Handoff::status)
        .isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void finalAuthorizationRefusalAfterCommittedClaimPreventsConfirmation() {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var winner = claim();
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch(),
                    () -> winner,
                    claim -> {
                      assertThat(claim).isSameAs(winner);
                      throw new IllegalStateException("authorization superseded");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("authorization superseded");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void bearerBudgetExhaustionAfterFinalAuthorizationKeepsClaimHeld() throws Exception {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var provider = client(transport, clock);
    var dispatch = dispatch();
    var claim = claim();
    Instant bearerExpiresAt = NOW.plusSeconds(30);
    Instant atMargin = bearerExpiresAt.minus(provider.confirmationTransportBudget());
    assertThat(bearerExpiresAt).isBefore(dispatch.validUntil());

    var handoff =
        provider.confirm(
            dispatch,
            () -> claim,
            authorized -> {
              assertThat(authorized).isSameAs(claim);
              when(clock.instant()).thenReturn(atMargin);
              return bearerExpiresAt;
            });

    verify(claim).takePermission(dispatch);
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void lostConfirmationResponseRecoversExistingActionWithoutRepeatingProviderPost()
      throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            "lost-response",
            invoice("requires_action"),
            intent("requires_action"));
    transport.loseConfirmationResponse = true;
    var original = dispatch();
    when(original.takeInitialCommandPermission()).thenReturn(true, false);
    var provider = client(transport);
    assertThatThrownBy(() ->
            provider.confirm(
                original,
                StripeHostingFirstInvoicePaymentClientTest::claim,
                claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(com.stripe.exception.ApiConnectionException.class);
    assertThat(
            provider
                .confirm(
                    original,
                    () -> {
                      throw new AssertionError("Retry of lost response cannot claim again");
                    },
                    claim -> BEARER_EXPIRES_AT)
                .status())
        .isEqualTo("requires_action");
    assertThat(transport.methods.stream().filter(RequestMethod.POST::equals).count()).isOne();
    assertThat(transport.paths)
        .allMatch(path -> !path.contains("checkout") && !path.endsWith("/payment_intents"));
  }

  @Test
  void inconclusiveRecoveryReadStaysHeldBeforeLaterExistingActionRecovery() throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            "lost-response",
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            invoice("requires_confirmation"),
            intent("requires_action"));
    transport.loseConfirmationResponse = true;
    var original = dispatch();
    when(original.takeInitialCommandPermission()).thenReturn(true, false);
    var provider = client(transport);

    assertThatThrownBy(() ->
            provider.confirm(
                original,
                StripeHostingFirstInvoicePaymentClientTest::claim,
                claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(com.stripe.exception.ApiConnectionException.class);
    assertThat(
            provider.confirm(
                original,
                StripeHostingFirstInvoicePaymentClientTest::claim,
                claim -> BEARER_EXPIRES_AT))
        .extracting(StripeHostingFirstInvoicePaymentClient.Handoff::status)
        .isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(
            provider.confirm(
                original,
                StripeHostingFirstInvoicePaymentClientTest::claim,
                claim -> BEARER_EXPIRES_AT))
        .extracting(StripeHostingFirstInvoicePaymentClient.Handoff::status)
        .isEqualTo("requires_action");

    assertThat(transport.methods.stream().filter(RequestMethod.POST::equals).count()).isOne();
    assertThat(transport.paths)
        .containsExactly(
            "/v1/invoices/in_exact",
            "/v1/payment_intents/pi_exact",
            "/v1/payment_intents/pi_exact/confirm",
            "/v1/invoices/in_exact",
            "/v1/payment_intents/pi_exact",
            "/v1/invoices/in_exact",
            "/v1/payment_intents/pi_exact");
    assertThat(transport.methods)
        .containsExactly(
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.POST,
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.GET);
  }

  @Test
  void changedSeparatelyRetrievedIntentCannotBeConfirmedAfterExactInvoiceRead() {
    for (String changedIntent :
        List.of(
            intent("requires_confirmation").replace("\"amount\":2400", "\"amount\":2500"),
            unassigned(intent("requires_payment_method")))) {
      var transport = new Transport(invoice("requires_confirmation"), changedIntent);
      assertThatThrownBy(() ->
              client(transport)
                  .confirm(
                      dispatch(),
                      () -> {
                        throw new AssertionError("Mismatched intent reached the command claim");
                      },
                      claim -> BEARER_EXPIRES_AT))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"requires_action", "processing", "succeeded"})
  void advancedExpandedIntentCannotClaimAnInitialCommandFromAnOlderDirectRead(String status) {
    var transport = new Transport(invoice(status), intent("requires_confirmation"));
    var dispatch = dispatch();

    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch,
                    () -> {
                      throw new AssertionError(
                          "Contradictory reads must not reach the command claim");
                    },
                    ignored -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    verify(dispatch, never()).takeInitialCommandPermission();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void directProcessingReadCanRecoverWithoutClaimAfterAnEligibleExpandedRead() throws Exception {
    var transport = new Transport(invoice("requires_confirmation"), intent("processing"));
    var dispatch = dispatch();
    var handoff =
        client(transport)
            .confirm(
                dispatch,
                () -> {
                  throw new AssertionError(
                      "Read-only provider recovery must not reach the command claim");
                },
                ignored -> BEARER_EXPIRES_AT);
    assertThat(handoff.status()).isEqualTo("processing");
    verify(dispatch, never()).takeInitialCommandPermission();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void sameTwoSecondAuthorizationAllowsOneCommandWhenProviderReadsDoNotConsumeBudget()
      throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            intent("processing"));
    var dispatch = dispatch();
    when(dispatch.validUntil()).thenReturn(NOW.plusSeconds(2));
    var winner = claim();
    var claims = new AtomicInteger();
    var handoff =
        client(transport, Clock.fixed(NOW, ZoneOffset.UTC))
            .confirm(
                dispatch,
                () -> {
                  claims.incrementAndGet();
                  return winner;
                },
                exact -> {
                  assertThat(exact).isSameAs(winner);
                  return BEARER_EXPIRES_AT;
                });

    assertThat(claims.get()).isOne();
    verify(dispatch).takeInitialCommandPermission();
    assertThat(handoff.status()).isEqualTo("processing");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
  }

  @Test
  void insufficientAuthorizationWindowAfterProviderReadsLeavesCommandUnclaimed() throws Exception {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var dispatch = dispatch();
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    when(dispatch.validUntil()).thenReturn(NOW.plusSeconds(2));
    transport.afterIntentRead = () -> when(clock.instant()).thenReturn(NOW.plusMillis(750));
    assertThat(
            client(transport, clock)
                .confirm(
                    dispatch,
                    () -> {
                      throw new AssertionError("Expired dispatch budget reached the claim");
                    },
                    ignored -> BEARER_EXPIRES_AT)
                .status())
        .isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    verify(dispatch, never()).takeInitialCommandPermission();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void expiryAfterClaimBeforePostKeepsOriginalCommandHeldAcrossRetries(boolean duringAuthorization)
      throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            invoice("requires_confirmation"),
            intent("requires_confirmation"));
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var provider = client(transport, clock);
    var original = dispatch();
    UUID originalRequestId = UUID.randomUUID();
    when(original.requestId()).thenReturn(originalRequestId);
    when(original.authorizationRequestId()).thenReturn(UUID.randomUUID());
    Instant expiredAt = original.validUntil().plusSeconds(1);
    var originalClaim = claim();
    var held = new AtomicBoolean();
    Supplier<CommandClaim> claimCommand =
        () -> {
          if (!held.compareAndSet(false, true)) return null;
          if (!duringAuthorization) when(clock.instant()).thenReturn(expiredAt);
          return originalClaim;
        };

    assertThatThrownBy(() ->
            provider.confirm(
                original,
                claimCommand,
                claimed -> {
                  assertThat(duringAuthorization).isTrue();
                  assertThat(claimed).isSameAs(originalClaim);
                  when(clock.instant()).thenReturn(expiredAt);
                  return BEARER_EXPIRES_AT;
                }))
        .hasMessage("Exact existing first-invoice provider binding refused")
        .isInstanceOfSatisfying(
            StripeHostingFirstInvoicePaymentClient.ExpiredBeforePost.class,
            observation -> {
              assertThat(observation.requestId()).isEqualTo(original.requestId());
              assertThat(observation.observedAt()).isEqualTo(expiredAt);
            });
    verify(originalClaim).takePermission(original);
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);

    assertThatThrownBy(() -> provider.confirm(original, claimCommand, claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Committed current billing-owner consent required");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);

    // Fresh consent keeps the original invoice and provider key, and cannot reclaim its command.
    var renewed = dispatch();
    when(renewed.requestId()).thenReturn(originalRequestId);
    when(renewed.authorizationRequestId()).thenReturn(UUID.randomUUID());
    when(renewed.validUntil()).thenReturn(NOW.plusSeconds(240));
    var retryClaimChecks = new AtomicInteger();
    var handoff =
        provider.confirm(
            renewed,
            () -> {
              retryClaimChecks.incrementAndGet();
              return claimCommand.get();
            },
            ignored -> {
              throw new AssertionError("Renewal must not authorize another command");
            });
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(retryClaimChecks).hasValue(1);
    verify(renewed).takeInitialCommandPermission();
    assertThat(transport.methods)
        .containsExactly(
            RequestMethod.GET, RequestMethod.GET, RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void expiryAfterDispatchDoesNotPermitAnotherCommandOrClientSecretDisclosure() {
    var transport = new Transport();
    var original = dispatch();
    when(original.validUntil()).thenReturn(NOW);
    when(original.takeInitialCommandPermission()).thenReturn(false);
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    original,
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transport.methods).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void budgetExhaustionAfterClaimCarriesExactNoSendObservation(boolean afterFinalAuthorization) {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var provider = client(transport, clock);
    var dispatch = dispatch();
    UUID requestId = UUID.randomUUID();
    when(dispatch.requestId()).thenReturn(requestId);
    Instant cutoff = dispatch.validUntil().minus(provider.confirmationTransportBudget());
    var claimedCommand = claim();

    assertThatThrownBy(() ->
            provider.confirm(
                dispatch,
                () -> {
                  if (!afterFinalAuthorization) when(clock.instant()).thenReturn(cutoff);
                  return claimedCommand;
                },
                claim -> {
                  assertThat(afterFinalAuthorization).isTrue();
                  assertThat(claim).isSameAs(claimedCommand);
                  when(clock.instant()).thenReturn(cutoff);
                  return BEARER_EXPIRES_AT;
                }))
        .isInstanceOfSatisfying(
            StripeHostingFirstInvoicePaymentClient.TransportBudgetBeforePost.class,
            observation -> {
              assertThat(observation.requestId()).isEqualTo(requestId);
              assertThat(observation.observedAt()).isEqualTo(cutoff);
              assertThat(observation.transportBudgetExhausted()).isTrue();
            });
    verify(claimedCommand).takePermission(dispatch);
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void exactSqlTransportRefusalCarriesDatabaseObservationWithoutPost() {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var provider = client(transport);
    var dispatch = dispatch();
    UUID requestId = UUID.randomUUID();
    when(dispatch.requestId()).thenReturn(requestId);
    var claimedCommand = claim();
    Instant observedAt = dispatch.validUntil().minus(provider.confirmationTransportBudget());
    var refused = mock(ClaimTransportBudgetRefused.class);
    when(refused.observedAtFor(claimedCommand)).thenReturn(observedAt);

    assertThatThrownBy(() ->
            provider.confirm(
                dispatch,
                () -> claimedCommand,
                claim -> {
                  assertThat(claim).isSameAs(claimedCommand);
                  throw refused;
                }))
        .isInstanceOfSatisfying(
            StripeHostingFirstInvoicePaymentClient.TransportBudgetBeforePost.class,
            observation -> {
              assertThat(observation.requestId()).isEqualTo(requestId);
              assertThat(observation.observedAt()).isEqualTo(observedAt);
              assertThat(observation.transportBudgetExhausted()).isTrue();
            });

    verify(refused).observedAtFor(claimedCommand);
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void exactSqlBearerBudgetRefusalLeavesConfirmationHeldWithoutPost() throws Exception {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var dispatch = dispatch();
    var claimedCommand = claim();
    var refusal = mock(ClaimBearerBudgetRefused.class);

    var handoff =
        client(transport)
            .confirm(
                dispatch,
                () -> claimedCommand,
                ignored -> {
                  throw refusal;
                });

    verify(refusal).requireClaim(claimedCommand);
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void creditBalancePartialPaymentAndAmountChangesRefuseRatherThanFallback() {
    String amountMismatch =
        invoice("requires_confirmation")
            .replace(
                "\"lines\":{\"has_more\":false,\"data\":[{\"object\":\"line_item\",\"amount\":2400",
                "\"lines\":{\"has_more\":false,\"data\":[{\"object\":\"line_item\",\"amount\":2300")
            .replace("\"total\":2400", "\"total\":2300")
            .replace("\"amount_due\":2400", "\"amount_due\":2300")
            .replace("\"amount_remaining\":2400", "\"amount_remaining\":2300")
            .replace(
                "\"payment_method\":\"pm_exact\",\"amount\":2400",
                "\"payment_method\":\"pm_exact\",\"amount\":2300");
    for (String response :
        List.of(
            invoice("succeeded").replace("\"amount_received\":2400", "\"amount_received\":2300"),
            amountMismatch,
            invoice("requires_confirmation").replace("\"is_default\":true", "\"is_default\":false"),
            invoice("requires_confirmation")
                .replace("\"lines\":{\"has_more\":false", "\"lines\":{\"has_more\":true"),
            invoice("requires_confirmation")
                .replace(
                    "\"payments\":{\"object\":\"list\",\"has_more\":false",
                    "\"payments\":{\"object\":\"list\",\"has_more\":true"),
            invoice("requires_confirmation")
                .replace("\"starting_balance\":0", "\"starting_balance\":100"),
            invoice("requires_confirmation").replace("\"total\":2400", "\"total\":2500"),
            invoice("requires_confirmation").replace("\"quantity\":1", "\"quantity\":2"),
            invoice("requires_confirmation")
                .replace("\"amount_remaining\":2400", "\"amount_remaining\":2300"))) {
      var transport = new Transport(response);
      assertThatThrownBy(() -> client(transport).observe(INVOICE))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.methods).containsExactly(RequestMethod.GET);
    }
  }

  @Test
  void captureRefusesIntentAmountThatDiffersFromOtherwiseExactOpenInvoice() {
    var binding = initialBinding();
    var transport =
        new Transport(
            subscription(binding, NOW.minusSeconds(60).getEpochSecond()),
            invoice("requires_confirmation")
                .replace(
                    "\"amount\":2400,\"amount_received\":0",
                    "\"amount\":2500,\"amount_received\":0"));

    assertThatThrownBy(() -> client(transport).capture(provisioningDispatch(binding), "sub_exact"))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(transport.paths)
        .containsExactly("/v1/subscriptions/sub_exact", "/v1/invoices/in_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @ParameterizedTest
  @MethodSource("invalidPaymentIntentIds")
  void invalidPaymentIntentIdReturnsTypedProviderRefusalDuringCapture(String paymentIntentId) {
    var binding = initialBinding();
    var transport =
        new Transport(
            subscription(binding, NOW.minusSeconds(60).getEpochSecond()),
            invoice("requires_confirmation")
                .replace("\"id\":\"pi_exact\"", "\"id\":\"" + paymentIntentId + "\""));

    assertThatThrownBy(() -> client(transport).capture(provisioningDispatch(binding), "sub_exact"))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(transport.paths)
        .containsExactly("/v1/subscriptions/sub_exact", "/v1/invoices/in_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  static Stream<String> invalidPaymentIntentIds() {
    return Stream.of("ch_exact", "pi_bad-id", "pi_" + "a".repeat(252));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ",\"status\":\"unexpected\""})
  void missingOrUnsupportedIntentStatusReturnsTypedProviderRefusal(String statusField) {
    var transport =
        new Transport(
            invoice("requires_confirmation")
                .replace(",\"status\":\"requires_confirmation\"", statusField));

    assertThatThrownBy(() -> client(transport).observe(INVOICE))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(transport.methods).containsExactly(RequestMethod.GET);
  }

  @Test
  void terminalUnpaidObservationRequiresVoidedOriginalAndSeparatelyRetrievedCanceledIntent()
      throws Exception {
    var transport = new Transport(terminalInvoice(), intent("canceled"));
    var evidence = client(transport).observeTerminalUnpaid(INVOICE, false);

    assertThat(evidence.invoiceId()).isEqualTo("in_exact");
    assertThat(evidence.paymentIntentId()).isEqualTo("pi_exact");
    assertThat(evidence.tupleDigest()).isEqualTo(INVOICE.digest());
    assertThat(evidence.readStartedAt()).isEqualTo(NOW);
    assertThat(evidence.observedAt()).isEqualTo(NOW);
    assertThat(transport.paths)
        .containsExactly("/v1/invoices/in_exact", "/v1/payment_intents/pi_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    assertThat(transport.params.getFirst())
        .containsEntry("expand", List.of("payments.data.payment.payment_intent"));
    assertThat(transport.options)
        .allSatisfy(options -> assertThat(options.getMaxNetworkRetries()).isZero());
  }

  @Test
  void terminalUnpaidObservationAcceptsMatchingCanceledUnassignedIntentWithoutCharge()
      throws Exception {
    var transport = new Transport(unassigned(terminalInvoice()), unassigned(intent("canceled")));

    var evidence = client(transport).observeTerminalUnpaid(INVOICE, true);

    assertThat(evidence.intentMethodUnassigned()).isTrue();
    assertThat(evidence.tupleDigest()).isEqualTo(INVOICE.digest());
    assertThat(transport.paths)
        .containsExactly("/v1/invoices/in_exact", "/v1/payment_intents/pi_exact");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void terminalUnpaidObservationRefusesConflictingMethodOrChargeOnUnassignedIntent() {
    String unassignedInvoice = unassigned(terminalInvoice());
    String unassignedIntent = unassigned(intent("canceled"));
    String chargedIntent =
        unassignedIntent.replace(
            "\"payment_method\":null", "\"payment_method\":null,\"latest_charge\":\"ch_prior\"");
    var transports =
        List.of(
            new Transport(unassignedInvoice, intent("canceled")),
            new Transport(terminalInvoice(), unassignedIntent),
            new Transport(unassignedInvoice, chargedIntent));
    for (var transport : transports) {
      assertThatThrownBy(() -> client(transport).observeTerminalUnpaid(INVOICE, true))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.paths)
          .containsExactly("/v1/invoices/in_exact", "/v1/payment_intents/pi_exact");
      assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    }

    var chargedInvoice = new Transport(unassignedInvoice.replace(unassignedIntent, chargedIntent));
    assertThatThrownBy(() -> client(chargedInvoice).observeTerminalUnpaid(INVOICE, true))
        .isInstanceOf(IllegalStateException.class);
    assertThat(chargedInvoice.paths).containsExactly("/v1/invoices/in_exact");
    assertThat(chargedInvoice.methods).containsExactly(RequestMethod.GET);
  }

  @Test
  void terminalUnpaidObservationRefusesChargeOnEitherAssignedIntentView() {
    String canceled = intent("canceled");
    String charged =
        canceled.replace(
            "\"payment_method\":\"pm_exact\"",
            "\"payment_method\":\"pm_exact\",\"latest_charge\":\"ch_prior\"");
    var expandedCharge = new Transport(terminalInvoice().replace(canceled, charged));
    assertThatThrownBy(() -> client(expandedCharge).observeTerminalUnpaid(INVOICE, false))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(expandedCharge.paths).containsExactly("/v1/invoices/in_exact");

    var retrievedCharge = new Transport(terminalInvoice(), charged);
    assertThatThrownBy(() -> client(retrievedCharge).observeTerminalUnpaid(INVOICE, false))
        .isInstanceOf(StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused.class);
    assertThat(retrievedCharge.paths)
        .containsExactly("/v1/invoices/in_exact", "/v1/payment_intents/pi_exact");
  }

  @Test
  void terminalUnpaidObservationRemainsAvailableAfterOriginalCheckoutExpiry() throws Exception {
    var expired =
        new AccountHostingFirstInvoicePayment(
            INVOICE.subscriptionId(),
            INVOICE.creationRequestId(),
            INVOICE.tenantId(),
            INVOICE.ownerAccountId(),
            INVOICE.paymentInstrumentId(),
            INVOICE.instrumentVersion(),
            INVOICE.providerSubscriptionId(),
            INVOICE.providerCustomerId(),
            INVOICE.providerPaymentMethodId(),
            INVOICE.invoiceId(),
            INVOICE.paymentIntentId(),
            INVOICE.amount(),
            INVOICE.currency(),
            INVOICE.quoteDigest(),
            INVOICE.providerPriceId(),
            INVOICE.providerQuantity(),
            INVOICE.billingPolicyVersion(),
            INVOICE.billingPolicyDigest(),
            INVOICE.livemode(),
            NOW.minusSeconds(200),
            NOW.minusSeconds(100));
    var transport = new Transport(terminalInvoice(), intent("canceled"));

    assertThat(client(transport).observeTerminalUnpaid(expired, false).observedAt()).isEqualTo(NOW);
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @Test
  void terminalUnpaidObservationRefusesPaidAmbiguousOrMismatchedProviderEvidence() {
    for (String response :
        List.of(
            terminalInvoice().replace("\"status\":\"void\"", "\"status\":\"paid\""),
            terminalInvoice().replace("\"amount_paid\":0", "\"amount_paid\":1"),
            terminalInvoice().replace("\"is_default\":true,", ""),
            terminalInvoice().replace("\"amount_remaining\":2400", "\"amount_remaining\":1"),
            terminalInvoice()
                .replace("\"lines\":{\"has_more\":false", "\"lines\":{\"has_more\":true"),
            terminalInvoice()
                .replace(
                    "\"payments\":{\"object\":\"list\",\"has_more\":false",
                    "\"payments\":{\"object\":\"list\",\"has_more\":true"),
            terminalInvoice().replace("\"price\":\"price_exact\"", "\"price\":\"price_other\""),
            terminalInvoice().replace("\"id\":\"pi_exact\"", "\"id\":\"pi_other\""))) {
      var transport = new Transport(response, intent("canceled"));
      assertThatThrownBy(() -> client(transport).observeTerminalUnpaid(INVOICE, false))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.methods).containsExactly(RequestMethod.GET);
    }

    for (String response :
        List.of(
            intent("canceled")
                .replace("\"payment_method\":\"pm_exact\"", "\"payment_method\":\"pm_other\""),
            intent("canceled").replace("\"customer\":\"cus_exact\"", "\"customer\":\"cus_other\""),
            intent("canceled").replace("\"amount\":2400", "\"amount\":2500"),
            intent("canceled").replace("\"amount_received\":0", "\"amount_received\":1"),
            intent("canceled").replace("\"status\":\"canceled\"", "\"status\":\"succeeded\""))) {
      var transport = new Transport(terminalInvoice(), response);
      assertThatThrownBy(() -> client(transport).observeTerminalUnpaid(INVOICE, false))
          .isInstanceOf(IllegalStateException.class);
      assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
    }
  }

  @Test
  void forgedUncommittedDispatchAndAmbientSqlRefuseBeforeProviderIo() {
    var transport = new Transport();
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    unindependentlyReadDispatch(),
                    StripeHostingFirstInvoicePaymentClientTest::claim,
                    claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> client(transport).observe(INVOICE))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transport.paths).isEmpty();
  }

  private static net.firedevops.firemud.accountservice.repository
          .AccountHostingFirstInvoicePaymentRepository.CommandClaim
      claim() {
    var claim =
        mock(
            net.firedevops.firemud.accountservice.repository
                .AccountHostingFirstInvoicePaymentRepository.CommandClaim.class);
    when(claim.takePermission(org.mockito.ArgumentMatchers.any())).thenReturn(true, false);
    return claim;
  }

  private static ConfirmationDispatch unindependentlyReadDispatch() {
    var dispatch = dispatch();
    when(dispatch.independentlyRead()).thenReturn(false);
    return dispatch;
  }

  private static ConfirmationDispatch dispatch() {
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.invoice()).thenReturn(INVOICE);
    when(dispatch.independentlyRead()).thenReturn(true);
    when(dispatch.initialCommandAvailable()).thenReturn(true);
    when(dispatch.takeInitialCommandPermission()).thenReturn(true);
    when(dispatch.providerIdempotencyId()).thenReturn(KEY);
    when(dispatch.validUntil()).thenReturn(NOW.plusSeconds(120));
    return dispatch;
  }

  @Test
  void freshAuthorizationCannotResendAfterLostConfirmationResponse() throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            "lost-response",
            invoice("requires_confirmation"),
            intent("requires_confirmation"));
    transport.loseConfirmationResponse = true;
    var provider = client(transport);
    var claimed = new AtomicBoolean();
    var original = dispatch();
    var renewed = dispatch();
    UUID originalRequestId = UUID.randomUUID();
    when(original.requestId()).thenReturn(originalRequestId);
    when(original.authorizationRequestId()).thenReturn(originalRequestId);
    when(renewed.requestId()).thenReturn(originalRequestId);
    when(renewed.authorizationRequestId()).thenReturn(UUID.randomUUID());

    assertThatThrownBy(() ->
            provider.confirm(
                original,
                () -> claimed.compareAndSet(false, true) ? claim() : null,
                claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(com.stripe.exception.ApiConnectionException.class);
    assertThat(claimed).isTrue();
    assertThat(renewed.requestId()).isEqualTo(original.requestId());
    assertThat(renewed.authorizationRequestId()).isNotEqualTo(original.authorizationRequestId());
    assertThat(
            provider
                .confirm(
                    renewed,
                    () -> claimed.compareAndSet(false, true) ? claim() : null,
                    claim -> BEARER_EXPIRES_AT)
                .status())
        .isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(transport.methods.stream().filter(RequestMethod.POST::equals).count()).isOne();
    assertThat(transport.options.get(2).getIdempotencyKey()).isEqualTo(KEY.toString());
  }

  @Test
  void renewedAuthorizationCanClaimUnsentOriginalWithItsOriginalKey() throws Exception {
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            invoice("requires_confirmation"),
            intent("requires_confirmation"),
            intent("requires_action"));
    var provider = client(transport);
    var original = dispatch();
    var renewed = dispatch();
    UUID originalRequestId = UUID.randomUUID();
    when(original.requestId()).thenReturn(originalRequestId);
    when(renewed.requestId()).thenReturn(originalRequestId);
    when(original.authorizationVersion()).thenReturn(1L);
    when(renewed.authorizationVersion()).thenReturn(2L);
    when(renewed.authorizationRequestId()).thenReturn(UUID.randomUUID());
    assertThat(renewed.authorizationRequestId()).isNotEqualTo(renewed.requestId());
    assertThat(renewed.authorizationVersion()).isGreaterThan(original.authorizationVersion());

    // The original owner does not commit a claim, so the first authorization never sends.
    var notConfirmed = provider.confirm(original, () -> null, claim -> BEARER_EXPIRES_AT);
    assertThat(notConfirmed.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(notConfirmed.clientSecret()).isNull();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);

    var renewedClaim = claim();
    assertThat(provider.confirm(renewed, () -> renewedClaim, claim -> BEARER_EXPIRES_AT).status())
        .isEqualTo("requires_action");
    verify(renewedClaim).takePermission(renewed);
    assertThat(transport.methods)
        .containsExactly(
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.GET,
            RequestMethod.POST);
    assertThat(transport.paths.getLast()).isEqualTo("/v1/payment_intents/pi_exact/confirm");
    assertThat(transport.options.getLast().getIdempotencyKey())
        .isEqualTo(original.providerIdempotencyId().toString());
  }

  @Test
  void failedOrUncertainDurableClaimNeverSendsProviderCommand() {
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    assertThatThrownBy(() ->
            client(transport)
                .confirm(
                    dispatch(),
                    () -> {
                      throw new IllegalStateException("claim commit unknown");
                    },
                    claim -> BEARER_EXPIRES_AT))
        .hasMessageContaining("claim commit unknown");
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  private static StripeHostingFirstInvoicePaymentClient client(Transport transport) {
    return client(transport, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static StripeHostingFirstInvoicePaymentClient client(Transport transport, Clock clock) {
    return new StripeHostingFirstInvoicePaymentClient(
        new com.stripe.StripeClient(transport),
        clock,
        Duration.ofMillis(250),
        Duration.ofSeconds(1));
  }

  private static String unassigned(String response) {
    return response.replace("\"payment_method\":\"pm_exact\"", "\"payment_method\":null");
  }

  private static ExpectedBinding initialBinding() {
    return new ExpectedBinding(
        "sub_exact",
        INVOICE.subscriptionId(),
        "cus_exact",
        "pm_exact",
        "price_exact",
        1,
        OperationType.SUBSCRIPTION_PROVISIONING,
        KEY,
        false);
  }

  private static ProviderDispatch provisioningDispatch(ExpectedBinding binding) {
    var dispatch = mock(ProviderDispatch.class);
    when(dispatch.readyForProviderIo()).thenReturn(true);
    when(dispatch.expectedBinding(binding.providerSubscriptionId())).thenReturn(binding);
    var claim = mock(ProvisioningClaim.class);
    var creation = mock(AccountSubscriptionCreationRecord.class);
    when(dispatch.claim()).thenReturn(claim);
    when(claim.creation()).thenReturn(creation);
    when(creation.planQuote())
        .thenReturn(new AccountHostingPlanQuote("basic", binding.providerPriceId(), 1, 1, 1, 1));
    return dispatch;
  }

  private static String subscription(ExpectedBinding binding, Long created) {
    return ("{\"object\":\"subscription\",\"id\":\"sub_exact\",\"customer\":\"cus_exact\","
            + "\"default_payment_method\":\"pm_exact\",\"livemode\":false,\"status\":\"incomplete\","
            + "\"latest_invoice\":\"in_exact\",\"created\":%s,"
            + "\"metadata\":{\"firemud_metadata_schema_version\":\"1\","
            + "\"firemud_operation_type\":\"subscription_provisioning\","
            + "\"firemud_operation_id\":\"%s\",\"firemud_subscription_id\":\"%s\"}}")
        .formatted(created, binding.operationId(), binding.subscriptionId());
  }

  private static String intent(String status) {
    return "{\"object\":\"payment_intent\",\"id\":\"pi_exact\",\"customer\":\"cus_exact\",\"payment_method\":\"pm_exact\","
        + "\"amount\":2400,\"amount_received\":"
        + ("succeeded".equals(status) ? 2400 : 0)
        + ",\"currency\":\"usd\",\"livemode\":false,"
        + "\"confirmation_method\":\"automatic\",\"client_secret\":\"pi_exact_secret_controlled\",\"status\":\""
        + status
        + "\"}";
  }

  private static String invoice(String status) {
    boolean paid = "succeeded".equals(status);
    return "{\"object\":\"invoice\",\"id\":\"in_exact\",\"customer\":\"cus_exact\",\"livemode\":false,\"billing_reason\":\"subscription_create\","
        + "\"parent\":{\"type\":\"subscription_details\",\"subscription_details\":{\"subscription\":\"sub_exact\"}},\"total\":2400,\"starting_balance\":0,\"amount_due\":2400,\"amount_paid\":"
        + (paid ? 2400 : 0)
        + ",\"amount_remaining\":"
        + (paid ? 0 : 2400)
        + ",\"currency\":\"usd\",\"status\":\""
        + (paid ? "paid" : "open")
        + "\",\"lines\":{\"has_more\":false,\"data\":[{\"object\":\"line_item\",\"amount\":2400,\"currency\":\"usd\",\"quantity\":1,\"pricing\":{\"type\":\"price_details\",\"price_details\":{\"price\":\"price_exact\"}}}]},\"payments\":{\"object\":\"list\",\"has_more\":false,\"data\":[{\"object\":\"invoice_payment\",\"id\":\"inpay_exact\",\"is_default\":true,"
        + "\"payment\":{\"type\":\"payment_intent\",\"payment_intent\":"
        + intent(status)
        + "}}]}}";
  }

  private static String terminalInvoice() {
    return invoice("canceled").replace("\"status\":\"open\"", "\"status\":\"void\"");
  }

  private static final class Transport implements StripeResponseGetter {
    private final List<String> responses;
    private boolean loseConfirmationResponse;
    private Runnable afterProviderResponse = () -> {};
    private Runnable afterIntentRead = () -> {};
    private final List<String> paths = new ArrayList<>();
    private final List<RequestMethod> methods = new ArrayList<>();
    private final List<Map<String, Object>> params = new ArrayList<>();
    private final List<RequestOptions> options = new ArrayList<>();

    private Transport(String... responses) {
      this.responses = List.of(responses);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends StripeObject> T request(
        BaseAddress base,
        RequestMethod method,
        String path,
        Map<String, Object> parameters,
        Type type,
        RequestOptions requestOptions,
        ApiMode mode)
        throws com.stripe.exception.StripeException {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      if (path.startsWith("/v1/invoices/")) {
        assertThat(method).isEqualTo(RequestMethod.GET);
        assertThat(parameters)
            .containsEntry("expand", List.of("payments.data.payment.payment_intent"));
      }
      int index = paths.size();
      paths.add(path);
      methods.add(method);
      params.add(parameters == null ? Map.of() : Map.copyOf(parameters));
      options.add(requestOptions);
      if (loseConfirmationResponse && method == RequestMethod.POST) {
        loseConfirmationResponse = false;
        throw new com.stripe.exception.ApiConnectionException(
            "Controlled lost confirmation response");
      }
      T response = (T) com.stripe.net.ApiResource.GSON.fromJson(responses.get(index), type);
      if (method == RequestMethod.POST) afterProviderResponse.run();
      if (method == RequestMethod.GET && path.startsWith("/v1/payment_intents/")) {
        afterIntentRead.run();
      }
      return response;
    }

    @Override
    public InputStream requestStream(
        BaseAddress base,
        RequestMethod method,
        String path,
        Map<String, Object> params,
        RequestOptions options,
        ApiMode mode) {
      throw new AssertionError("Streaming is unsupported");
    }
  }
}
