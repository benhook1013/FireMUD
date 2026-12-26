package net.firedevops.firemud.accountservice.service.session;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.micrometer.core.annotation.Timed;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import net.firedevops.firemud.accountservice.config.AccountTokenProperties;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class SessionServiceImpl implements SessionService {
  private final StringRedisTemplate redisTemplate;
  private final AccountTokenProperties tokenProperties;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Dependencies are injected and managed by Spring")
  public SessionServiceImpl(
      @CoordinationRedis StringRedisTemplate redisTemplate,
      AccountTokenProperties tokenProperties) {
    this.redisTemplate = redisTemplate;
    this.tokenProperties = tokenProperties;
  }

  @Override
  @Timed(value = "session.store")
  public void storeSession(Long tenantId, Long accountId, String token) {
    storeSession(tenantId, accountId, token, tokenProperties.getSessionExpirationMs());
  }

  @Override
  @Timed(value = "session.store_ttl")
  public void storeSession(Long tenantId, Long accountId, String token, long expirationMs) {
    Duration ttl = Duration.ofMillis(expirationMs);
    redisTemplate.opsForValue().set(accountKey(accountId, token), accountId.toString(), ttl);
    redisTemplate.opsForValue().set(tenantKey(tenantId, token), accountId.toString(), ttl);
  }

  @Override
  @Timed(value = "session.store_account")
  public void storeAccountSession(Long accountId, String token, long expirationMs) {
    redisTemplate
        .opsForValue()
        .set(accountKey(accountId, token), accountId.toString(), Duration.ofMillis(expirationMs));
  }

  @Override
  public void removeAccountSessionByHash(Long accountId, String hash) {
    net.firedevops.firemud.accountservice.dto.AccountLogoutRequestDigest.validateTokenHash(hash);
    // A false reply means the key is already absent. A missing Redis reply proves nothing.
    if (redisTemplate.delete(accountKeyByHash(accountId, hash)) == null) {
      throw new IllegalStateException("Session removal was not acknowledged");
    }
  }

  @Override
  @Timed(value = "session.get")
  public Long getAccountId(Long tenantId, String token) {
    String value = redisTemplate.opsForValue().get(tenantKey(tenantId, token));
    return parseRequiredLong(value).orElse(null);
  }

  @Override
  @Timed(value = "session.account_active")
  public boolean isAccountSessionActive(Long accountId, String token) {
    return parseRequiredLong(redisTemplate.opsForValue().get(accountKey(accountId, token)))
        .filter(accountId::equals)
        .isPresent();
  }

  private String accountKey(Long accountId, String token) {
    return accountKeyByHash(accountId, tokenHash(token));
  }

  private String accountKeyByHash(Long accountId, String hash) {
    return "session:auth:account:" + accountId + ":" + hash;
  }

  private String tenantKey(Long tenantId, String token) {
    return "session:auth:tenant:" + tenantId + ":" + tokenHash(token);
  }

  static String tokenHash(String token) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 digest unavailable", ex);
    }
  }

  private static Optional<Long> parseRequiredLong(String value) {
    if (value == null) {
      return Optional.empty();
    }
    try {
      long parsed = Long.parseLong(value);
      return parsed <= 0 ? Optional.empty() : Optional.of(parsed);
    } catch (NumberFormatException ex) {
      return Optional.empty();
    }
  }
}
