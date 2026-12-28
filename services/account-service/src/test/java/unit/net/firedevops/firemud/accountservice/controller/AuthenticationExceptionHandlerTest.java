package net.firedevops.firemud.accountservice.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

class AuthenticationExceptionHandlerTest {

  private final AuthenticationExceptionHandler handler = new AuthenticationExceptionHandler();

  @ParameterizedTest
  @CsvSource({"1, 1", "1000, 1", "1501, 2", "300000, 300"})
  void preservesPolicyRetryGuidanceWithoutRoundingDown(long millis, String seconds) {
    var response =
        handler.handleAuthenticationException(AuthenticationException.retryLater(millis));
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo(seconds);
    assertThat(response.getBody().error().code()).isEqualTo("AUTH_RETRY_LATER");
    assertThat(response.getBody().error().message())
        .isEqualTo("Authentication must be retried later");
  }

  @Test
  void olderSqlContentionDenialsStillProvideABoundedRetryHint() {
    var response =
        handler.handleAuthenticationException(
            new AuthenticationException(
                "AUTH_RETRY_LATER", "Authentication must be retried later"));
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, -1L, Long.MAX_VALUE})
  void rejectsInvalidRetryMetadata(long millis) {
    assertThatThrownBy(
            () -> {
              throw AuthenticationException.retryLater(millis);
            })
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void mapsExactMissingSourceOwnerDenialToSafeUnavailableWithoutInternalDetails() {
    var response =
        handler.handleAccountSourceUnavailable(
            new net.firedevops.firemud.accountservice.repository
                .AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException());
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("AUTH_UNAVAILABLE");
    assertThat(response.getBody().error().message()).isEqualTo("Account authority is unavailable");
  }

  @Test
  void mapsAuthenticationAuthorityUnavailableToServiceUnavailable() {
    var response =
        handler.handleAuthenticationException(
            new AuthenticationException("AUTH_UNAVAILABLE", "retry later"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("AUTH_UNAVAILABLE");
  }

  @Test
  void mapsEntitlementAuthorityUnavailableToServiceUnavailable() {
    var response =
        handler.handleAuthenticationException(
            new AuthenticationException("ENTITLEMENT_UNAVAILABLE", "retry later"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("ENTITLEMENT_UNAVAILABLE");
  }

  @Test
  void retainsUnauthorizedStatusForOrdinaryAuthenticationFailure() {
    var response =
        handler.handleAuthenticationException(
            new AuthenticationException("INVALID_CREDENTIALS", "invalid credentials"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("INVALID_CREDENTIALS");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "CONNECT_TOKEN_REJECTED",
        "NON_PUBLIC_ENROLLMENT_REQUIRED",
        "PUBLIC_PRODUCTION_ADMISSION_DENIED",
        "JOIN_REQUIRED",
        "TENANT_BILLING_BLOCKED"
      })
  void mapsAuthenticatedAdmissionDenialsToForbidden(String code) {
    var response =
        handler.handleAuthenticationException(new AuthenticationException(code, "denied"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody().error().code()).isEqualTo(code);
    assertThat(response.getBody().error().message()).isEqualTo("denied");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ADMISSION_POINTER_UNAVAILABLE", "CONNECT_SCOPE_MISMATCH"})
  void mapsInvalidOrStaleAdmissionRoutingEvidenceToConflict(String code) {
    var response =
        handler.handleAuthenticationException(new AuthenticationException(code, "rediscover"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getBody().error().code()).isEqualTo(code);
    assertThat(response.getBody().error().message()).isEqualTo("rediscover");
  }
}
