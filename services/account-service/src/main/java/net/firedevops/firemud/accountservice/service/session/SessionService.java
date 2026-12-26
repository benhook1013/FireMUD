package net.firedevops.firemud.accountservice.service.session;

public interface SessionService {
  void storeSession(Long tenantId, Long accountId, String token);

  void storeSession(Long tenantId, Long accountId, String token, long expirationMs);

  void storeAccountSession(Long accountId, String token, long expirationMs);

  Long getAccountId(Long tenantId, String token);

  void removeAccountSessionByHash(Long accountId, String hash);

  boolean isAccountSessionActive(Long accountId, String token);
}
