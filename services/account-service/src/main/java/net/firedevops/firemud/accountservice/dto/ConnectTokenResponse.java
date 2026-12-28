package net.firedevops.firemud.accountservice.dto;

import java.util.UUID;

/** Browser-safe metadata returned after the connect token is set in a cookie. */
public record ConnectTokenResponse(
    UUID accountId,
    UUID tenantId,
    UUID gameInstanceId,
    String realmSlug,
    String connectScopeId,
    String requestId,
    String issuedAt,
    String expiresAt,
    boolean replayed) {

  public static ConnectTokenResponse from(ConnectTokenResult result) {
    return new ConnectTokenResponse(
        result.accountId(),
        result.tenantId(),
        result.gameInstanceId(),
        result.realmSlug(),
        result.connectScopeId(),
        result.requestId(),
        result.issuedAt(),
        result.expiresAt(),
        result.replayed());
  }
}
