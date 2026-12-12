package net.firedevops.firemud.accountservice.controller;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService.OriginalAccountBearerTimeRefused;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader;
import net.firedevops.firemud.accountservice.service.session.AccountHostingFirstInvoicePaymentService;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose;
import net.firedevops.firemud.common.ApiResponse;
import net.firedevops.firemud.common.ErrorDetail;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Registered only by the isolated receiving composition; production activation remains held. */
@org.springframework.web.bind.annotation.RestController
@org.springframework.context.annotation.Profile("isolated-checkout-receiving")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    prefix = "firemud.account.checkout-receiving",
    name = "enabled",
    havingValue = "true")
@RequestMapping("/billing/hosting/subscriptions/{subscriptionId}/first-invoice")
public final class AccountHostingFirstInvoiceController {
  private static final Pattern TUPLE_DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");

  private final AccountHostingFirstInvoicePaymentService payments;

  public AccountHostingFirstInvoiceController(AccountHostingFirstInvoicePaymentService payments) {
    this.payments = Objects.requireNonNull(payments);
  }

  @GetMapping
  public ResponseEntity<AccountHostingFirstInvoicePaymentService.OwnerView> read(
      HttpServletRequest transport,
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable UUID subscriptionId) {
    return noStore(payments.describeOwner(bearer(transport, authorization), subscriptionId));
  }

  @PostMapping("/reauthenticate")
  public ResponseEntity<ReauthenticationResponse> reauthenticate(
      HttpServletRequest transport,
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable UUID subscriptionId,
      @RequestBody ReauthenticationRequest request) {
    String token = bearer(transport, authorization);
    var binding = request.billingBinding();
    if (binding == null
        || binding.originalRequestId() == null
        || binding.expectedRowVersion() <= 0
        || binding.expectedAuthorizationVersion() == null
        || binding.expectedAuthorizationVersion() < 0
        || binding.invoiceExpiresAt() == null
        || binding.authorizationPurpose() == null) {
      throw new IllegalArgumentException("Explicit invoice binding required");
    }
    requireAcceptedTupleDigest(binding.acceptedTupleDigest());
    return noStore(
        new ReauthenticationResponse(
            payments.reauthenticate(
                token,
                subscriptionId,
                request.requestId(),
                request.confirmationRequestId(),
                binding.originalRequestId(),
                binding.expectedRowVersion(),
                binding.expectedAuthorizationVersion(),
                binding.acceptedTupleDigest(),
                binding.invoiceExpiresAt(),
                binding.authorizationPurpose(),
                request.email(),
                request.secret())));
  }

  @PostMapping("/confirm")
  public ResponseEntity<ConfirmationResponse> confirm(
      HttpServletRequest transport,
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable UUID subscriptionId,
      @RequestBody ConfirmationRequest request)
      throws StripeException {
    String token = bearer(transport, authorization);
    if (!request.acceptCharge())
      throw new IllegalArgumentException("Explicit exact charge consent required");
    if (request.reauthenticationEvidenceId() == null) {
      throw new IllegalArgumentException("Explicit reauthentication evidence ID required");
    }
    if (request.requestId() == null) {
      throw new IllegalArgumentException("Explicit confirmation request ID required");
    }
    requireAcceptedTupleDigest(request.acceptedTupleDigest());
    var handoff =
        payments.confirm(
            token,
            subscriptionId,
            request.requestId(),
            request.expectedRowVersion(),
            request.reauthenticationEvidenceId(),
            request.acceptedTupleDigest());
    return noStore(new ConfirmationResponse(handoff.status(), handoff.clientSecret()));
  }

  /** Fresh explicit owner consent on the unchanged original payment operation. */
  @PostMapping("/renew")
  public ResponseEntity<ConfirmationResponse> renew(
      HttpServletRequest transport,
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable UUID subscriptionId,
      @RequestBody RenewalRequest request)
      throws StripeException {
    String token = bearer(transport, authorization);
    if (request.expectedAuthorizationVersion() == null) {
      throw new IllegalArgumentException("Explicit authorization version required");
    }
    if (!request.acceptCharge())
      throw new IllegalArgumentException("Explicit exact charge consent required");
    if (request.reauthenticationEvidenceId() == null) {
      throw new IllegalArgumentException("Explicit reauthentication evidence ID required");
    }
    if (request.requestId() == null || request.authorizationRequestId() == null) {
      throw new IllegalArgumentException("Explicit renewal operation IDs required");
    }
    requireAcceptedTupleDigest(request.acceptedTupleDigest());
    var handoff =
        payments.renew(
            token,
            subscriptionId,
            request.requestId(),
            request.authorizationRequestId(),
            request.expectedRowVersion(),
            request.expectedAuthorizationVersion(),
            request.reauthenticationEvidenceId(),
            request.acceptedTupleDigest());
    return noStore(new ConfirmationResponse(handoff.status(), handoff.clientSecret()));
  }

  private static void requireAcceptedTupleDigest(String digest) {
    if (digest == null || !TUPLE_DIGEST.matcher(digest).matches()) {
      throw new IllegalArgumentException("Explicit canonical accepted tuple digest required");
    }
  }

  /** Server-only intake adapter; not an owner browser endpoint and not registered here. */
  public AccountHostingFirstInvoicePaymentService.Completion signedCompletion(
      String payload, String signature) throws SignatureVerificationException, StripeException {
    return payments.completeSigned(payload, signature);
  }

  @ExceptionHandler({
    net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader
        .RegistryUnavailableException.class,
    net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
        .SignerSourceUnavailableException.class,
    net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceUnavailableException.class,
    net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier
        .VerificationUnavailableException.class,
    RestrictionProjectionUnavailableException.class,
    AccountAuthorityUnavailable.class,
    net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository
        .SourceEvidenceUnavailableException.class,
    org.springframework.dao.DataAccessException.class,
    org.springframework.transaction.TransactionException.class
  })
  public ResponseEntity<ErrorResponse> authenticationUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .cacheControl(CacheControl.noStore())
        .body(new ErrorResponse("AUTH_UNAVAILABLE"));
  }

  @ExceptionHandler({
    net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException.class,
    AccountControlUiActorService.AccountBearerCurrentnessRefused.class,
    OriginalAccountBearerTimeRefused.class,
    AccountRestrictionRefused.class,
    AccountControlUiRegistryReader.RegistryRefusedException.class,
    net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
        .SignerReceiptRefusedException.class
  })
  public ResponseEntity<ErrorResponse> authenticationRefused() {
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
        .cacheControl(CacheControl.noStore())
        .body(new ErrorResponse("AUTH_SESSION_REVOKED"));
  }

  @ExceptionHandler(AuthenticationException.class)
  public ResponseEntity<?> credentialRefused(AuthenticationException failure) {
    if ("INVALID_CREDENTIALS".equals(failure.getCode())
        || "AUTH_INVALID_CREDENTIALS".equals(failure.getCode())) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
          .cacheControl(CacheControl.noStore())
          .body(ApiResponse.error(new ErrorDetail(failure.getCode(), "Invalid credentials")));
    }
    if ("AUTH_UNAVAILABLE".equals(failure.getCode())) return authenticationUnavailable();
    return authenticationRefused();
  }

  @ExceptionHandler(StripeException.class)
  public ResponseEntity<ErrorResponse> providerUncertain() {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .cacheControl(CacheControl.noStore())
        .body(new ErrorResponse("FIRST_INVOICE_PROVIDER_UNCERTAIN"));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorResponse> invalidRequest() {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .cacheControl(CacheControl.noStore())
        .body(new ErrorResponse("FIRST_INVOICE_INVALID_REQUEST"));
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ErrorResponse> evidenceRefused() {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .cacheControl(CacheControl.noStore())
        .body(new ErrorResponse("FIRST_INVOICE_EVIDENCE_REFUSED"));
  }

  public record ErrorResponse(String code) {}

  private static String bearer(HttpServletRequest transport, String authorization) {
    if (transport == null
        || !transport.isSecure()
        || authorization == null
        || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
        || authorization.length() <= 7
        || authorization.substring(7).isBlank()) {
      throw new ResponseStatusException(
          HttpStatus.UNAUTHORIZED, "Protected HTTPS control-ui authentication required");
    }
    return authorization.substring(7);
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.PRAGMA, "no-cache")
        .body(body);
  }

  public record ReauthenticationRequest(
      UUID requestId,
      UUID confirmationRequestId,
      BillingReauthenticationBinding billingBinding,
      String email,
      String secret) {
    public ReauthenticationRequest(
        UUID requestId, UUID confirmationRequestId, String email, String secret) {
      this(requestId, confirmationRequestId, null, email, secret);
    }

    @Override
    public String toString() {
      return "HostingBillingReauthenticationRequest[redacted]";
    }
  }

  public record BillingReauthenticationBinding(
      UUID originalRequestId,
      @JsonDeserialize(using = RowVersionDeserializer.class) long expectedRowVersion,
      @JsonDeserialize(using = AuthorizationVersionDeserializer.class)
          Long expectedAuthorizationVersion,
      String acceptedTupleDigest,
      @JsonDeserialize(using = InvoiceExpiryDeserializer.class) Instant invoiceExpiresAt,
      @JsonDeserialize(using = BillingPurposeDeserializer.class)
          BillingAuthorizationPurpose authorizationPurpose) {}

  public static final class InvoiceExpiryDeserializer extends ValueDeserializer<Instant> {
    @Override
    public Instant deserialize(JsonParser parser, DeserializationContext context) {
      if (parser.currentToken() == JsonToken.VALUE_STRING) {
        try {
          return Instant.parse(parser.getText());
        } catch (java.time.format.DateTimeParseException ignored) {
          // Report a stable request error without echoing the submitted value.
        }
      }
      return context.reportInputMismatch(
          Instant.class, "invoiceExpiresAt must be a JSON date-time string");
    }
  }

  public static final class BillingPurposeDeserializer
      extends ValueDeserializer<BillingAuthorizationPurpose> {
    @Override
    public BillingAuthorizationPurpose deserialize(
        JsonParser parser, DeserializationContext context) {
      if (parser.currentToken() == JsonToken.VALUE_STRING) {
        try {
          return BillingAuthorizationPurpose.valueOf(parser.getText());
        } catch (IllegalArgumentException ignored) {
          // Report a stable request error without echoing the submitted value.
        }
      }
      return context.reportInputMismatch(
          BillingAuthorizationPurpose.class, "authorizationPurpose must be a named JSON string");
    }
  }

  public record ReauthenticationResponse(UUID evidenceId) {}

  public record ConfirmationRequest(
      UUID requestId,
      @JsonDeserialize(using = RowVersionDeserializer.class) long expectedRowVersion,
      UUID reauthenticationEvidenceId,
      String acceptedTupleDigest,
      @JsonDeserialize(using = LiteralConsentDeserializer.class) boolean acceptCharge) {}

  public static final class LiteralConsentDeserializer extends ValueDeserializer<Boolean> {
    private static final Object CONSENT_READ = new Object();

    @Override
    public Boolean deserialize(JsonParser parser, DeserializationContext context) {
      // These are top-level request DTOs. Track explicit consent once per document read.
      if (context.getAttribute(CONSENT_READ) != null) {
        return context.reportInputMismatch(Boolean.class, "acceptCharge must be supplied once");
      }
      context.setAttribute(CONSENT_READ, Boolean.TRUE);
      if (parser.currentToken() == JsonToken.VALUE_TRUE) {
        return true;
      }
      if (parser.currentToken() == JsonToken.VALUE_FALSE) {
        return false;
      }
      return context.reportInputMismatch(Boolean.class, "acceptCharge must be a JSON boolean");
    }

    @Override
    public Boolean getNullValue(DeserializationContext context) {
      return context.reportInputMismatch(Boolean.class, "acceptCharge must be a JSON boolean");
    }
  }

  public static final class RowVersionDeserializer extends ValueDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) {
      if (parser.currentToken() == JsonToken.VALUE_NUMBER_INT) {
        long version = parser.getLongValue();
        if (version > 0) return version;
      }
      return getNullValue(context);
    }

    @Override
    public Long getNullValue(DeserializationContext context) {
      return context.reportInputMismatch(
          Long.class, "expectedRowVersion must be a positive JSON integer");
    }
  }

  public static final class AuthorizationVersionDeserializer extends ValueDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) {
      if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
        return context.reportInputMismatch(
            Long.class, "expectedAuthorizationVersion must be a nonnegative JSON integer");
      }
      long version = parser.getLongValue();
      if (version < 0) {
        return context.reportInputMismatch(
            Long.class, "expectedAuthorizationVersion must be a nonnegative JSON integer");
      }
      return version;
    }
  }

  public record ConfirmationResponse(String status, String clientSecret) {
    @Override
    public String toString() {
      return "HostingFirstInvoiceConfirmationResponse[redacted]";
    }
  }

  public record RenewalRequest(
      UUID requestId,
      UUID authorizationRequestId,
      @JsonDeserialize(using = RowVersionDeserializer.class) long expectedRowVersion,
      @JsonDeserialize(using = AuthorizationVersionDeserializer.class)
          Long expectedAuthorizationVersion,
      UUID reauthenticationEvidenceId,
      String acceptedTupleDigest,
      @JsonDeserialize(using = LiteralConsentDeserializer.class) boolean acceptCharge) {}
}
