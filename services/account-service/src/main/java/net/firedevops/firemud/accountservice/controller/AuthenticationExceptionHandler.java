package net.firedevops.firemud.accountservice.controller;

import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.ApiResponse;
import net.firedevops.firemud.common.ErrorDetail;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps {@link AuthenticationException} to a structured API error so clients keep seeing predictable
 * responses.
 */
@RestControllerAdvice
public class AuthenticationExceptionHandler {
  /** Source writes roll back before MVC translates this exact owner denial. */
  @ExceptionHandler(
      net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository
          .SourceEvidenceUnavailableException.class)
  public ResponseEntity<ApiResponse<ErrorDetail>> handleAccountSourceUnavailable(
      net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository
              .SourceEvidenceUnavailableException
          ex) {
    return handleAuthenticationException(
        new AuthenticationException("AUTH_UNAVAILABLE", "Account authority is unavailable"));
  }

  private static final java.util.Set<String> FORBIDDEN_CODES =
      java.util.Set.of(
          "CONNECT_TOKEN_REJECTED",
          "NON_PUBLIC_ENROLLMENT_REQUIRED",
          "PUBLIC_PRODUCTION_ADMISSION_DENIED",
          "JOIN_REQUIRED",
          "TENANT_BILLING_BLOCKED");
  private static final java.util.Set<String> CONFLICT_CODES =
      java.util.Set.of(
          "ADMISSION_POINTER_UNAVAILABLE", "CONNECT_SCOPE_MISMATCH", "RESPONSE_RECOVERY_EXPIRED");
  private static final java.util.Set<String> UNAVAILABLE_CODES =
      java.util.Set.of(
          "AUTH_UNAVAILABLE",
          "AUTH_ABUSE_CONTROL_UNAVAILABLE",
          "ENTITLEMENT_UNAVAILABLE",
          "CONNECT_REPLAY_PROTECTION_UNAVAILABLE");

  @ExceptionHandler(AuthenticationException.class)
  public ResponseEntity<ApiResponse<ErrorDetail>> handleAuthenticationException(
      AuthenticationException ex) {
    ErrorDetail detail = new ErrorDetail(ex.getCode(), ex.getMessage());
    HttpStatus status =
        UNAVAILABLE_CODES.contains(ex.getCode())
            ? HttpStatus.SERVICE_UNAVAILABLE
            : FORBIDDEN_CODES.contains(ex.getCode())
                ? HttpStatus.FORBIDDEN
                : CONFLICT_CODES.contains(ex.getCode())
                    ? HttpStatus.CONFLICT
                    : "AUTH_RETRY_LATER".equals(ex.getCode())
                        ? HttpStatus.TOO_MANY_REQUESTS
                        : HttpStatus.UNAUTHORIZED;
    if (status == HttpStatus.TOO_MANY_REQUESTS) {
      // Retry-After uses whole seconds. Round up rather than inviting a retry
      // before the bounded owner policy interval. Older contention producers
      // without a supplied interval still get a conservative one-second hint.
      Long millis = ex.getRetryAfterMillis();
      long seconds = millis == null ? 1 : Math.ceilDiv(millis, 1_000L);
      return ResponseEntity.status(status)
          .header(HttpHeaders.RETRY_AFTER, Long.toString(seconds))
          .body(ApiResponse.error(detail));
    }
    return new ResponseEntity<>(ApiResponse.error(detail), status);
  }
}
