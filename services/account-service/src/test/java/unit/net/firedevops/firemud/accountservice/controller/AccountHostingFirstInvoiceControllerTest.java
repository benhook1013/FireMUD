package net.firedevops.firemud.accountservice.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.service.session.AccountHostingFirstInvoicePaymentService;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

class AccountHostingFirstInvoiceControllerTest {
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void ownerStatusSerializesTheObservationalOriginalReferenceWithNoStore(boolean hasOriginal)
      throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    UUID subscription = UUID.randomUUID();
    UUID original = hasOriginal ? UUID.randomUUID() : null;
    when(service.describeOwner("controlled-bearer", subscription))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentService.OwnerView(
                subscription,
                "in_exact",
                "pi_exact",
                UUID.randomUUID(),
                "2400",
                "usd",
                "sha256:" + "a".repeat(64),
                3,
                "AWAITING_PAYMENT",
                java.time.Instant.parse("2099-01-01T00:00:00Z"),
                null,
                original,
                0));
    registeredController(service)
        .perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/billing/hosting/subscriptions/" + subscription + "/first-invoice")
                .secure(true)
                .header("Authorization", "Bearer controlled-bearer"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Cache-Control", "no-store"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.preRowOriginalRequestId")
                .value(
                    hasOriginal
                        ? org.hamcrest.Matchers.equalTo(original.toString())
                        : org.hamcrest.Matchers.nullValue()))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.confirmationRequestId")
                .value(org.hamcrest.Matchers.nullValue()))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.authorizationVersion")
                .value(0))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.reauthenticationEvidenceId")
                .doesNotExist())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.clientSecret")
                .doesNotExist());
  }

  @Test
  void reauthenticationRequiresExplicitInvoiceBinding() throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    UUID subscription = UUID.randomUUID();
    UUID requestId = UUID.randomUUID();
    UUID authorizationRequestId = UUID.randomUUID();
    registeredController(service)
        .perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/billing/hosting/subscriptions/"
                        + subscription
                        + "/first-invoice/reauthenticate")
                .secure(true)
                .header("Authorization", "Bearer controlled-bearer")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\""
                        + requestId
                        + "\",\"confirmationRequestId\":\""
                        + authorizationRequestId
                        + "\",\"email\":\"owner@example.test\""
                        + ",\"secret\":\"controlled-secret\"}"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isBadRequest());
    verifyNoInteractions(service);
  }

  @Test
  void reauthenticationRefusesAbsentExpiryBeforeCallingTheOwner() {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var controller = new AccountHostingFirstInvoiceController(service);
    var transport = mock(HttpServletRequest.class);
    when(transport.isSecure()).thenReturn(true);
    var binding =
        new AccountHostingFirstInvoiceController.BillingReauthenticationBinding(
            UUID.randomUUID(),
            1L,
            0L,
            "sha256:" + "a".repeat(64),
            null,
            net.firedevops.firemud.accountservice.service.session
                .AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose
                .INITIAL_CONFIRMATION);
    var request =
        new AccountHostingFirstInvoiceController.ReauthenticationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            binding,
            "owner@example.test",
            "controlled-secret");
    assertThatThrownBy(() ->
            controller.reauthenticate(transport, "Bearer controlled", UUID.randomUUID(), request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit invoice binding required");
    verifyNoInteractions(service);
  }

  @Test
  void authorizationVersionIsAnExactJsonIntegerInBothRequestRecords() {
    var mapper = new tools.jackson.databind.ObjectMapper();
    var renewal = AccountHostingFirstInvoiceController.RenewalRequest.class;
    var binding = AccountHostingFirstInvoiceController.BillingReauthenticationBinding.class;
    var valid =
        mapper
            .createObjectNode()
            .put("expectedRowVersion", 4L)
            .put("expectedAuthorizationVersion", 7L);
    assertThat(
            mapper
                .treeToValue(valid.deepCopy().put("acceptCharge", true), renewal)
                .expectedAuthorizationVersion())
        .isEqualTo(7L);
    assertThat(mapper.treeToValue(valid, binding).expectedAuthorizationVersion()).isEqualTo(7L);
    var invalid =
        mapper
            .createObjectNode()
            .put("expectedRowVersion", 4L)
            .put("expectedAuthorizationVersion", 1.5);
    assertThatThrownBy(
            () -> mapper.treeToValue(invalid.deepCopy().put("acceptCharge", true), renewal))
        .hasMessageContaining("expectedAuthorizationVersion");
    assertThatThrownBy(() -> mapper.treeToValue(invalid, binding))
        .hasMessageContaining("expectedAuthorizationVersion");
  }

  @Test
  void authorizationVersionMustBePresentButMayBeExplicitlyZero() throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var controller = new AccountHostingFirstInvoiceController(service);
    var transport = mock(HttpServletRequest.class);
    when(transport.isSecure()).thenReturn(true);
    var mapper = new tools.jackson.databind.ObjectMapper();
    var renewalType = AccountHostingFirstInvoiceController.RenewalRequest.class;
    var bindingType = AccountHostingFirstInvoiceController.BillingReauthenticationBinding.class;
    UUID subscription = UUID.randomUUID();
    UUID proofRequest = UUID.randomUUID();
    UUID original = UUID.randomUUID();
    String digest = "sha256:" + "a".repeat(64);
    Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
    var purpose = BillingAuthorizationPurpose.INITIAL_CONFIRMATION;
    var completeBinding =
        mapper
            .createObjectNode()
            .put("originalRequestId", original.toString())
            .put("expectedRowVersion", 1L)
            .put("expectedAuthorizationVersion", 0L)
            .put("acceptedTupleDigest", digest)
            .put("invoiceExpiresAt", expiry.toString())
            .put("authorizationPurpose", purpose.name());
    var renewalJson =
        mapper
            .createObjectNode()
            .put("requestId", UUID.randomUUID().toString())
            .put("authorizationRequestId", original.toString())
            .put("expectedRowVersion", 4L)
            .put("reauthenticationEvidenceId", proofRequest.toString())
            .put("acceptedTupleDigest", digest)
            .put("acceptCharge", true);
    var renewal = mapper.treeToValue(renewalJson, renewalType);
    var numericExpiry = completeBinding.deepCopy().put("invoiceExpiresAt", 1_800_000_000.0);
    assertThatThrownBy(() -> mapper.treeToValue(numericExpiry, bindingType))
        .hasMessageContaining("invoiceExpiresAt must be a JSON date-time string");
    var ordinalPurpose = completeBinding.deepCopy().put("authorizationPurpose", 0);
    assertThatThrownBy(() -> mapper.treeToValue(ordinalPurpose, bindingType))
        .hasMessageContaining("authorizationPurpose must be a named JSON string");
    var stringOrdinalPurpose = completeBinding.deepCopy().put("authorizationPurpose", "0");
    assertThatThrownBy(() -> mapper.treeToValue(stringOrdinalPurpose, bindingType))
        .hasMessageContaining("authorizationPurpose must be a named JSON string");
    var missingVersion = completeBinding.deepCopy();
    missingVersion.remove("expectedAuthorizationVersion");
    var binding = mapper.treeToValue(missingVersion, bindingType);
    assertThatThrownBy(
            () -> controller.renew(transport, "Bearer controlled", UUID.randomUUID(), renewal))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit authorization version required");
    var request =
        new AccountHostingFirstInvoiceController.ReauthenticationRequest(
            proofRequest, original, binding, "owner@example.test", "controlled-secret");
    assertThatThrownBy(
            () -> controller.reauthenticate(transport, "Bearer controlled", subscription, request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit invoice binding required");
    var noncanonical = completeBinding.deepCopy().put("acceptedTupleDigest", "not-canonical");
    var noncanonicalRequest =
        new AccountHostingFirstInvoiceController.ReauthenticationRequest(
            proofRequest,
            original,
            mapper.treeToValue(noncanonical, bindingType),
            "owner@example.test",
            "controlled-secret");
    assertThatThrownBy(() ->
            controller.reauthenticate(
                transport, "Bearer controlled", subscription, noncanonicalRequest))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("canonical accepted tuple digest");
    verifyNoInteractions(service);
    assertThat(
            mapper
                .readValue(
                    "{\"expectedRowVersion\":4,\"expectedAuthorizationVersion\":0,\"acceptCharge\":true}",
                    renewalType)
                .expectedAuthorizationVersion())
        .isZero();
    var explicitZero =
        new AccountHostingFirstInvoiceController.ReauthenticationRequest(
            proofRequest,
            original,
            mapper.treeToValue(completeBinding, bindingType),
            "owner@example.test",
            "controlled-secret");
    controller.reauthenticate(transport, "Bearer controlled", subscription, explicitZero);
    verify(service)
        .reauthenticate(
            "controlled",
            subscription,
            proofRequest,
            original,
            original,
            1L,
            0L,
            digest,
            expiry,
            purpose,
            "owner@example.test",
            "controlled-secret");
  }

  @Test
  void dependencyUnavailabilityIsNotReportedAsRevocationAndNeverDisclosesSecrets() {
    var controller =
        new AccountHostingFirstInvoiceController(
            mock(AccountHostingFirstInvoicePaymentService.class));
    var unavailable = controller.authenticationUnavailable();
    assertThat(unavailable.getStatusCode().value()).isEqualTo(503);
    assertThat(unavailable.getBody().code()).isEqualTo("AUTH_UNAVAILABLE");
    assertThat(unavailable.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(controller.authenticationRefused().getStatusCode().value()).isEqualTo(401);
  }

  @Test
  void insecureTransportAndMissingControlUiBearerCannotReadOrDiscloseCheckout() {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var controller = new AccountHostingFirstInvoiceController(service);
    var transport = mock(HttpServletRequest.class);
    assertThatThrownBy(() -> controller.read(transport, "Bearer controlled", UUID.randomUUID()))
        .isInstanceOf(ResponseStatusException.class);
    when(transport.isSecure()).thenReturn(true);
    assertThatThrownBy(() -> controller.read(transport, null, UUID.randomUUID()))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(() -> controller.read(transport, "Bearer ", UUID.randomUUID()))
        .isInstanceOf(ResponseStatusException.class);
    verifyNoInteractions(service);
  }

  @ParameterizedTest
  @MethodSource("ownerFailures")
  void exactControllerExceptionMappingPreservesStatusAndNoStore(
      RuntimeException failure, int expectedStatus, String expectedCode) throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    UUID subscription = UUID.randomUUID();
    when(service.describeOwner("controlled-bearer", subscription)).thenThrow(failure);
    var mvc = registeredController(service);

    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/billing/hosting/subscriptions/" + subscription + "/first-invoice")
                .secure(true)
                .header("Authorization", "Bearer controlled-bearer"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .is(expectedStatus))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Cache-Control", "no-store"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .json(
                    "{\"code\":\"" + expectedCode + "\"}",
                    org.springframework.test.json.JsonCompareMode.STRICT));
  }

  static Stream<Arguments> ownerFailures() {
    return Stream.of(
        Arguments.of(mock(AccountAuthorityUnavailable.class), 503, "AUTH_UNAVAILABLE"),
        Arguments.of(mock(AccountRestrictionRefused.class), 401, "AUTH_SESSION_REVOKED"),
        Arguments.of(
            new net.firedevops.firemud.accountservice.repository
                .AccountPlatformRestrictionOperationRepository
                .RestrictionProjectionUnavailableException(),
            503,
            "AUTH_UNAVAILABLE"),
        Arguments.of(
            new net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
                .SignerSourceUnavailableException(),
            503,
            "AUTH_UNAVAILABLE"),
        Arguments.of(
            new org.springframework.transaction.CannotCreateTransactionException(
                "private database connection detail"),
            503,
            "AUTH_UNAVAILABLE"),
        Arguments.of(
            new org.springframework.transaction.TransactionSystemException(
                "private transaction detail"),
            503,
            "AUTH_UNAVAILABLE"),
        Arguments.of(
            new org.springframework.transaction.UnexpectedRollbackException(
                "private rollback detail"),
            503,
            "AUTH_UNAVAILABLE"),
        Arguments.of(
            new AccountAsymmetricJwtVerifier.VerificationException(), 401, "AUTH_SESSION_REVOKED"),
        Arguments.of(
            new net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                .AccountBearerCurrentnessRefused(),
            401,
            "AUTH_SESSION_REVOKED"),
        Arguments.of(
            mock(
                net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService
                    .OriginalAccountBearerTimeRefused.class),
            401,
            "AUTH_SESSION_REVOKED"),
        Arguments.of(
            new net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
                .SignerReceiptRefusedException(),
            401,
            "AUTH_SESSION_REVOKED"),
        Arguments.of(
            new net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader
                .RegistryRefusedException(),
            401,
            "AUTH_SESSION_REVOKED"),
        Arguments.of(
            new IllegalArgumentException("private request detail"),
            400,
            "FIRST_INVOICE_INVALID_REQUEST"),
        Arguments.of(
            new IllegalStateException("private evidence detail"),
            409,
            "FIRST_INVOICE_EVIDENCE_REFUSED"));
  }

  @Test
  void typedSourceUnavailableUsesTheExistingOwningAvailabilityHandler() throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    UUID subscription = UUID.randomUUID();
    when(service.describeOwner("controlled-bearer", subscription))
        .thenThrow(new AccountAsymmetricJwtVerifier.VerificationUnavailableException());
    var mvc = registeredController(service);

    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/billing/hosting/subscriptions/" + subscription + "/first-invoice")
                .secure(true)
                .header("Authorization", "Bearer controlled-bearer"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isServiceUnavailable())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Cache-Control", "no-store"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                .value("AUTH_UNAVAILABLE"));
  }

  private static org.springframework.test.web.servlet.MockMvc registeredController(
      AccountHostingFirstInvoicePaymentService service) {
    // Register only this prepared controller in the test; production activation remains held.
    return MockMvcBuilders.standaloneSetup(new AccountHostingFirstInvoiceController(service))
        .setCustomHandlerMapping(() ->
            new RequestMappingHandlerMapping() {
              @Override
              protected boolean isHandler(Class<?> beanType) {
                return AccountHostingFirstInvoiceController.class.equals(beanType);
              }
            })
        .build();
  }

  @Test
  void passwordAndClientSecretNeverAppearInRequestOrResponseDiagnosticStrings() {
    assertThat(
            new AccountHostingFirstInvoiceController.ReauthenticationRequest(
                    UUID.randomUUID(), UUID.randomUUID(), "owner@example.test", "controlled-secret")
                .toString())
        .doesNotContain("controlled-secret", "owner@example.test");
    assertThat(
            new AccountHostingFirstInvoiceController.ConfirmationResponse(
                    "requires_action", "pi_exact_secret_controlled")
                .toString())
        .doesNotContain("secret_controlled");
  }

  @Test
  void rowVersionRequiresAnExactPositiveJsonIntegerAcrossOwnerRequests() {
    var mapper = new tools.jackson.databind.ObjectMapper();
    var binding = AccountHostingFirstInvoiceController.BillingReauthenticationBinding.class;
    var confirmation = AccountHostingFirstInvoiceController.ConfirmationRequest.class;
    var renewal = AccountHostingFirstInvoiceController.RenewalRequest.class;
    var positive = mapper.createObjectNode().put("expectedRowVersion", 4L);
    var consent = positive.deepCopy().put("acceptCharge", true);
    assertThat(mapper.treeToValue(positive, binding).expectedRowVersion()).isEqualTo(4L);
    assertThat(mapper.treeToValue(consent, confirmation).expectedRowVersion()).isEqualTo(4L);
    assertThat(mapper.treeToValue(consent, renewal).expectedRowVersion()).isEqualTo(4L);
    for (var row :
        java.util.List.of(
            positive.deepCopy().put("expectedRowVersion", 4.9),
            positive.deepCopy().put("expectedRowVersion", 0),
            mapper.createObjectNode())) {
      assertThatThrownBy(() -> mapper.treeToValue(row, binding))
          .hasMessageContaining("expectedRowVersion");
      var rowConsent = row.deepCopy().put("acceptCharge", true);
      assertThatThrownBy(() -> mapper.treeToValue(rowConsent, confirmation))
          .hasMessageContaining("expectedRowVersion");
      assertThatThrownBy(() -> mapper.treeToValue(rowConsent, renewal))
          .hasMessageContaining("expectedRowVersion");
    }
  }

  @Test
  void consentDecoderRejectsDuplicateMembersAndKeepsLiteralConsent() {
    var mapper = new tools.jackson.databind.ObjectMapper();
    var type = AccountHostingFirstInvoiceController.ConfirmationRequest.class;
    var renewal = AccountHostingFirstInvoiceController.RenewalRequest.class;
    var literal = mapper.createObjectNode().put("expectedRowVersion", 4).put("acceptCharge", true);
    assertThat(mapper.treeToValue(literal, renewal).acceptCharge()).isTrue();
    var text = literal.deepCopy().put("acceptCharge", "true");
    assertThatThrownBy(() -> mapper.treeToValue(text, type)).hasMessageContaining("acceptCharge");
    assertThatThrownBy(() -> mapper.treeToValue(text, renewal))
        .hasMessageContaining("acceptCharge");
    assertThat(
            mapper
                .readValue("{\"expectedRowVersion\":4,\"acceptCharge\":true}", type)
                .acceptCharge())
        .isTrue();
    assertThat(
            mapper
                .readValue("{\"expectedRowVersion\":4,\"acceptCharge\":false}", type)
                .acceptCharge())
        .isFalse();
    var duplicateConsent =
        "{\"expectedRowVersion\":4,\"acceptCharge\":false,\"acceptCharge\":false}";
    assertThatThrownBy(() -> mapper.readValue(duplicateConsent, type))
        .isInstanceOf(tools.jackson.core.JacksonException.class)
        .hasMessageContaining("acceptCharge");
    assertThatThrownBy(() -> mapper.readValue(duplicateConsent, renewal))
        .isInstanceOf(tools.jackson.core.JacksonException.class)
        .hasMessageContaining("acceptCharge");
  }

  @Test
  void exactChargeConsentIsRequiredBeforeProviderWork() {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var controller = new AccountHostingFirstInvoiceController(service);
    var transport = mock(HttpServletRequest.class);
    when(transport.isSecure()).thenReturn(true);
    var request =
        new AccountHostingFirstInvoiceController.ConfirmationRequest(
            UUID.randomUUID(), 3, UUID.randomUUID(), "sha256:" + "a".repeat(64), false);
    assertThatThrownBy(
            () -> controller.confirm(transport, "Bearer controlled", UUID.randomUUID(), request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit exact charge consent required");
    verifyNoInteractions(service);
  }

  @Test
  void renewedConsentAlsoRequiresSecureCurrentOwnerAndExplicitChargeApproval() {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var controller = new AccountHostingFirstInvoiceController(service);
    var transport = mock(HttpServletRequest.class);
    UUID subscription = UUID.randomUUID();
    assertThatThrownBy(() ->
            controller.renew(transport, "Bearer controlled", subscription, renewalRequest(true)))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            failure -> assertThat(failure.getStatusCode().value()).isEqualTo(401));

    when(transport.isSecure()).thenReturn(true);
    assertThatThrownBy(() ->
            controller.renew(transport, "Bearer controlled", subscription, renewalRequest(false)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit exact charge consent required");
    verifyNoInteractions(service);
  }

  @Test
  void confirmationAndRenewalRejectMissingProofOrDigestBeforeCallingTheOwner() throws Exception {
    var service = mock(AccountHostingFirstInvoicePaymentService.class);
    var mvc = registeredController(service);
    UUID subscription = UUID.randomUUID();
    for (String operation : new String[] {"confirm", "renew"}) {
      var request =
          tools.jackson.databind.json.JsonMapper.builder()
              .build()
              .createObjectNode()
              .put("requestId", UUID.randomUUID().toString())
              .put("expectedRowVersion", 3)
              .put("acceptedTupleDigest", "sha256:" + "a".repeat(64))
              .put("acceptCharge", true);
      if ("renew".equals(operation)) {
        request.put("authorizationRequestId", UUID.randomUUID().toString());
        request.put("expectedAuthorizationVersion", 1);
      }
      var missingProof = request.deepCopy();
      request.put("reauthenticationEvidenceId", UUID.randomUUID().toString());
      var missingOperation = request.deepCopy();
      missingOperation.remove("renew".equals(operation) ? "authorizationRequestId" : "requestId");
      var refusedConsent = request.deepCopy().put("acceptCharge", false);
      var missingDigest = request.deepCopy();
      missingDigest.remove("acceptedTupleDigest");
      var blankDigest = request.deepCopy().put("acceptedTupleDigest", " ");
      var malformedDigest =
          request.deepCopy().put("acceptedTupleDigest", "sha256:" + "A".repeat(64));
      for (var invalid :
          java.util.List.of(
              missingProof,
              missingOperation,
              refusedConsent,
              missingDigest,
              blankDigest,
              malformedDigest)) {
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                        "/billing/hosting/subscriptions/"
                            + subscription
                            + "/first-invoice/"
                            + operation)
                    .secure(true)
                    .header("Authorization", "Bearer controlled-bearer")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content(invalid.toString()))
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                    .isBadRequest())
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                    .value("FIRST_INVOICE_INVALID_REQUEST"));
      }
    }
    verifyNoInteractions(service);
  }

  private static AccountHostingFirstInvoiceController.RenewalRequest renewalRequest(
      boolean acceptCharge) {
    return new AccountHostingFirstInvoiceController.RenewalRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        3,
        1L,
        UUID.randomUUID(),
        "sha256:" + "a".repeat(64),
        acceptCharge);
  }
}
