package net.firedevops.firemud.accountservice.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.jsonwebtoken.MalformedJwtException;
import java.util.UUID;
import java.util.stream.Stream;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceController;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceWebhookController;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService;
import net.firedevops.firemud.accountservice.service.session.AccountHostingFirstInvoicePaymentService;
import net.firedevops.firemud.common.security.HttpAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

class AccountCheckoutHttpAuthInterceptorTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void exactOwnerUsesActualAccountActorAndDoesNotInvokeHmacMiddleware(boolean sharedAuthEnabled)
      throws Exception {
    var legacy = mock(JwtUtil.class);
    var actors = mock(AccountControlUiActorService.class);
    var properties = new HttpAuthProperties();
    properties.setEnabled(sharedAuthEnabled);
    var interceptor = new AccountCheckoutHttpAuthInterceptor(legacy, properties, actors);
    var request =
        new MockHttpServletRequest(
            "GET", "/billing/hosting/subscriptions/" + UUID.randomUUID() + "/first-invoice");
    request.setSecure(true);
    request.addHeader("Authorization", "Bearer asymmetric-control-ui");
    when(actors.authenticateAccount("asymmetric-control-ui"))
        .thenReturn(mock(AccountControlUiActorService.AccountAuthenticatedActor.class));
    var controller =
        new AccountHostingFirstInvoiceController(
            mock(AccountHostingFirstInvoicePaymentService.class));
    var handler =
        new HandlerMethod(
            controller,
            AccountHostingFirstInvoiceController.class.getMethod(
                "read", jakarta.servlet.http.HttpServletRequest.class, String.class, UUID.class));
    assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
    verify(actors).authenticateAccount("asymmetric-control-ui");
    verifyNoInteractions(legacy);
  }

  @Test
  void forgedForwardedSchemeAndMissingOrRejectedBearerNeverReachOwner() throws Exception {
    var legacy = mock(JwtUtil.class);
    var actors = mock(AccountControlUiActorService.class);
    var interceptor =
        new AccountCheckoutHttpAuthInterceptor(legacy, new HttpAuthProperties(), actors);
    var request =
        new MockHttpServletRequest("GET", "/billing/hosting/subscriptions/x/first-invoice");
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("Authorization", "Bearer rejected");
    var controller =
        new AccountHostingFirstInvoiceController(
            mock(AccountHostingFirstInvoicePaymentService.class));
    var handler =
        new HandlerMethod(
            controller,
            AccountHostingFirstInvoiceController.class.getMethod(
                "read", jakarta.servlet.http.HttpServletRequest.class, String.class, UUID.class));
    var response = new MockHttpServletResponse();
    assertThat(interceptor.preHandle(request, response, handler)).isFalse();
    assertThat(response.getStatus()).isEqualTo(401);
    verifyNoInteractions(actors);
    var missingBearerRequest =
        new MockHttpServletRequest("GET", "/billing/hosting/subscriptions/x/first-invoice");
    missingBearerRequest.setSecure(true);
    var missingBearerResponse = new MockHttpServletResponse();
    assertThat(interceptor.preHandle(missingBearerRequest, missingBearerResponse, handler))
        .isFalse();
    assertThat(missingBearerResponse.getStatus()).isEqualTo(401);
    verifyNoInteractions(actors, legacy);
    request.setSecure(true);
    doThrow(mock(AccountRestrictionRefused.class)).when(actors).authenticateAccount("rejected");
    var secureResponse = new MockHttpServletResponse();
    assertThat(interceptor.preHandle(request, secureResponse, handler)).isFalse();
    assertThat(secureResponse.getStatus()).isEqualTo(401);
  }

  @ParameterizedTest
  @MethodSource("unavailableAuthorities")
  void unavailableAuthorityDoesNotMisreportSessionRevocation(RuntimeException failure)
      throws Exception {
    var actors = mock(AccountControlUiActorService.class);
    var interceptor =
        new AccountCheckoutHttpAuthInterceptor(
            mock(JwtUtil.class), new HttpAuthProperties(), actors);
    var controller =
        new AccountHostingFirstInvoiceController(
            mock(AccountHostingFirstInvoicePaymentService.class));
    var handler =
        new HandlerMethod(
            controller,
            AccountHostingFirstInvoiceController.class.getMethod(
                "read", jakarta.servlet.http.HttpServletRequest.class, String.class, UUID.class));
    var request =
        new MockHttpServletRequest("GET", "/billing/hosting/subscriptions/x/first-invoice");
    request.setSecure(true);
    request.addHeader("Authorization", "Bearer controlled");
    doThrow(failure).when(actors).authenticateAccount("controlled");
    var response = new MockHttpServletResponse();
    assertThat(interceptor.preHandle(request, response, handler)).isFalse();
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getHeader("Pragma")).isEqualTo("no-cache");
    assertThat(response.getContentAsString()).isEmpty();
    verify(actors).authenticateAccount("controlled");
    verifyNoMoreInteractions(actors);
  }

  static Stream<RuntimeException> unavailableAuthorities() {
    return Stream.of(
        mock(AccountAuthorityUnavailable.class),
        new net.firedevops.firemud.accountservice.repository
            .AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException(),
        new org.jooq.exception.DataAccessException("private database connection detail"),
        new net.firedevops.firemud.accountservice.repository
            .AccountPlatformRestrictionOperationRepository
            .RestrictionProjectionUnavailableException(),
        registryFailure(() -> null),
        registryFailure(() -> mock(io.lettuce.core.api.StatefulRedisConnection.class)),
        new net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
            .SignerSourceUnavailableException(),
        new net.firedevops.firemud.common.security.AccountPublicJwksCache
            .SourceUnavailableException(),
        new org.springframework.transaction.CannotCreateTransactionException(
            "private database connection detail"),
        new org.springframework.transaction.TransactionSystemException(
            "private transaction detail"),
        new org.springframework.transaction.UnexpectedRollbackException("private rollback detail"));
  }

  private static RuntimeException registryFailure(
      net.firedevops.firemud.accountservice.service.session
              .AccountCoordinationPinnedConnectionProvider
          provider) {
    try {
      new net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader(
              provider)
          .readActive("a".repeat(64));
      throw new AssertionError("Expected unavailable registry");
    } catch (
        net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader
                .RegistryUnavailableException
            failure) {
      return failure;
    }
  }

  @Test
  void unrelatedBillingHandlerDoesNotInheritTheExactOwnerException() throws Exception {
    var actors = mock(AccountControlUiActorService.class);
    var legacy = mock(JwtUtil.class);
    var properties = new HttpAuthProperties();
    properties.setEnabled(true);
    var interceptor = new AccountCheckoutHttpAuthInterceptor(legacy, properties, actors);
    when(legacy.parseToken("ordinary-billing-request"))
        .thenThrow(new MalformedJwtException("controlled invalid token"));
    var request = new MockHttpServletRequest("GET", "/billing/arbitrary");
    request.setSecure(true);
    request.addHeader("Authorization", "Bearer ordinary-billing-request");
    var handler =
        new HandlerMethod(
            new UnrelatedBillingHandler(), UnrelatedBillingHandler.class.getMethod("read"));
    var response = new MockHttpServletResponse();
    assertThat(interceptor.preHandle(request, response, handler)).isFalse();
    assertThat(response.getStatus()).isEqualTo(401);
    verify(legacy).parseToken("ordinary-billing-request");
    var disabled = new AccountCheckoutHttpAuthInterceptor(legacy, new HttpAuthProperties(), actors);
    var unprotectedResponse = new MockHttpServletResponse();
    assertThat(disabled.preHandle(request, unprotectedResponse, handler)).isTrue();
    assertThat(unprotectedResponse.getStatus()).isEqualTo(200);
    verifyNoMoreInteractions(legacy);
    verifyNoInteractions(actors);
  }

  static final class UnrelatedBillingHandler {
    public String read() {
      return "ordinary billing view";
    }
  }

  @Test
  void webhookUsesItsOwnSignatureBoundaryWithoutAcceptingUserAuthority() throws Exception {
    var actors = mock(AccountControlUiActorService.class);
    var jwt = mock(JwtUtil.class);
    var properties = new HttpAuthProperties();
    properties.setEnabled(true);
    var interceptor = new AccountCheckoutHttpAuthInterceptor(jwt, properties, actors);
    var controller =
        new AccountHostingFirstInvoiceWebhookController(
            mock(AccountHostingFirstInvoicePaymentService.class));
    var handler =
        new HandlerMethod(
            controller,
            AccountHostingFirstInvoiceWebhookController.class.getMethod(
                "receive", jakarta.servlet.http.HttpServletRequest.class));
    var request = new MockHttpServletRequest("POST", "/billing/hosting/webhook");
    request.setSecure(true);
    assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
    verifyNoInteractions(jwt, actors);
  }
}
