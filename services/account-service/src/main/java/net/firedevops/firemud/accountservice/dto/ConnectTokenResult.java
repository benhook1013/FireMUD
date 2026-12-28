package net.firedevops.firemud.accountservice.dto;

import java.util.UUID;

/** One issued gameplay connect token. The token leaves Account only in its HttpOnly cookie. */
public record ConnectTokenResult(
    UUID accountId,
    UUID tenantId,
    UUID gameInstanceId,
    String realmSlug,
    String connectScopeId,
    String connectToken,
    String requestId,
    String issuedAt,
    String expiresAt,
    boolean replayed) {

  @Override
  public String toString() {
    return "ConnectTokenResult[redacted]";
  }
}
