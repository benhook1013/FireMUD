package net.firedevops.firemud.accountservice.service.exception;

import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy;

/** Signals a login failure that should be surfaced to callers via explicit error codes. */
public final class AuthenticationException extends RuntimeException {
  private final String code;
  private final Long retryAfterMillis;

  public AuthenticationException(String code, String message) {
    super(message);
    this.code = code;
    this.retryAfterMillis = null;
  }

  public AuthenticationException(String code, String message, Throwable cause) {
    super(message, cause);
    this.code = code;
    this.retryAfterMillis = null;
  }

  private AuthenticationException(long retryAfterMillis) {
    super("Authentication must be retried later");
    this.code = AuthenticationErrorCodes.RETRY_LATER;
    if (retryAfterMillis < 1
        || retryAfterMillis > AccountCredentialAbusePolicy.MAX_EXACT_REDIS_INTEGER) {
      throw new IllegalArgumentException("Invalid authentication retry interval");
    }
    this.retryAfterMillis = retryAfterMillis;
  }

  /** A bounded owner-provided retry hint, not a guarantee that the next attempt succeeds. */
  public static AuthenticationException retryLater(long retryAfterMillis) {
    return new AuthenticationException(retryAfterMillis);
  }

  public Long getRetryAfterMillis() {
    return retryAfterMillis;
  }

  public String getCode() {
    return code;
  }
}
