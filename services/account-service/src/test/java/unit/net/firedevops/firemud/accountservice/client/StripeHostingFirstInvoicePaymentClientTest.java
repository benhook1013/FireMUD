package net.firedevops.firemud.accountservice.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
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
import java.util.stream.Stream;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ExpectedBinding;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.OperationType;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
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
    assertThat(transport.params.get(2))
        .containsEntry("payment_method", "pm_exact")
        .containsEntry("use_stripe_sdk", true);
    assertThat(transport.options.get(2).getIdempotencyKey()).isEqualTo(KEY.toString());
    assertThat(transport.options)
        .allSatisfy(options -> assertThat(options.getMaxNetworkRetries()).isZero());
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
    var recovery = dispatch();
    when(recovery.takeInitialCommandPermission()).thenReturn(false);
    var handoff =
        client(transport)
            .confirm(
                recovery,
                () -> {
                  throw new AssertionError("Provider recovery must not claim the command");
                },
                claim -> {
                  throw new AssertionError("Provider recovery must not authorize dispatch");
                });
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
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
  void claimLeavingOnlyTheProviderTimeoutBudgetPreventsConfirm() throws Exception {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var dispatch = dispatch();
    var claim = claim();
    var atMargin = dispatch.validUntil().minusMillis(1_250);
    var handoff =
        client(transport, clock)
            .confirm(
                dispatch,
                () -> {
                  when(clock.instant()).thenReturn(atMargin);
                  return claim;
                },
                ignored -> BEARER_EXPIRES_AT);

    verify(claim).takePermission(dispatch);
    assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
    assertThat(handoff.clientSecret()).isNull();
    assertThat(transport.methods).containsExactly(RequestMethod.GET, RequestMethod.GET);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void finalAuthorizationLeavingOnlyTheProviderTimeoutBudgetPreventsConfirm(boolean limitedByBearer)
      throws Exception {
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(NOW);
    var transport =
        new Transport(invoice("requires_confirmation"), intent("requires_confirmation"));
    var dispatch = dispatch();
    var claim = claim();
    Instant bearerExpiresAt = limitedByBearer ? NOW.plusSeconds(30) : BEARER_EXPIRES_AT;
    var atMargin = (limitedByBearer ? bearerExpiresAt : dispatch.validUntil()).minusMillis(1_250);

    var handoff =
        client(transport, clock)
            .confirm(
                dispatch,
                () -> claim,
                authorized -> {
                  assertThat(authorized).isSameAs(claim);
                  when(clock.instant()).thenReturn(atMargin);
                  return bearerExpiresAt;
                });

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
                    StripeHostingFirstInvoicePaymentClientTest::claim,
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
    var transport =
        new Transport(
            invoice("requires_confirmation"),
            intent("requires_confirmation").replace("\"amount\":2400", "\"amount\":2500"));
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
                    claim -> BEARER_EXPIRES_AT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Exact existing first-invoice provider binding refused");
    assertThat(transport.methods)
        .containsExactly(RequestMethod.GET, RequestMethod.GET, RequestMethod.POST);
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
            invoice("requires_confirmation").replace("\"has_more\":false", "\"has_more\":true"),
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
    var claimed = new java.util.concurrent.atomic.AtomicBoolean();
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
        + "\",\"lines\":{\"has_more\":false,\"data\":[{\"object\":\"line_item\",\"amount\":2400,\"currency\":\"usd\",\"quantity\":1,\"pricing\":{\"type\":\"price_details\",\"price_details\":{\"price\":\"price_exact\"}}}]},\"payments\":{\"object\":\"list\",\"has_more\":false,\"data\":[{\"object\":\"invoice_payment\",\"id\":\"inpay_exact\","
        + "\"payment\":{\"type\":\"payment_intent\",\"payment_intent\":"
        + intent(status)
        + "}}]}}";
  }

  private static final class Transport implements StripeResponseGetter {
    private final List<String> responses;
    private boolean loseConfirmationResponse;
    private Runnable afterProviderResponse = () -> {};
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
