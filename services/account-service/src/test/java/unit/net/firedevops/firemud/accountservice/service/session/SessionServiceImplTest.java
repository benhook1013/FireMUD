package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.HexFormat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class SessionServiceImplTest {
  private StringRedisTemplate redisTemplate;
  private ValueOperations<String, String> valueOperations;
  private SessionServiceImpl service;

  @BeforeEach
  void setUp() {
    redisTemplate = mock(StringRedisTemplate.class);
    valueOperations = mock(ValueOperations.class);
    when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    service =
        new SessionServiceImpl(
            redisTemplate,
            new net.firedevops.firemud.accountservice.config.AccountTokenProperties());
  }

  @Test
  void storeSessionWritesHashedAccountAndTenantAllowlistKeys() {
    service.storeSession(7L, 11L, "token-123", 5000L);

    String tokenHash = sha256("token-123");
    verify(valueOperations)
        .set("session:auth:account:11:" + tokenHash, "11", Duration.ofMillis(5000L));
    verify(valueOperations)
        .set("session:auth:tenant:7:" + tokenHash, "11", Duration.ofMillis(5000L));
  }

  @Test
  void storeAccountSessionWritesOnlyTheAccountAllowlistKey() {
    service.storeAccountSession(11L, "token-123", 5000L);

    verify(valueOperations)
        .set("session:auth:account:11:" + sha256("token-123"), "11", Duration.ofMillis(5000L));
    verifyNoMoreInteractions(valueOperations);
  }

  @Test
  void accountSessionIsActiveChecksTheAccountAllowlistKey() {
    when(valueOperations.get("session:auth:account:11:" + sha256("token-123"))).thenReturn("11");

    assertThat(service.isAccountSessionActive(11L, "token-123")).isTrue();
  }

  @Test
  void accountSessionIsInactiveForAnotherStoredAccount() {
    when(valueOperations.get("session:auth:account:11:" + sha256("token-123"))).thenReturn("12");

    assertThat(service.isAccountSessionActive(11L, "token-123")).isFalse();
  }

  @Test
  void accountSessionIsInactiveForMalformedStoredAccount() {
    when(valueOperations.get("session:auth:account:11:" + sha256("token-123")))
        .thenReturn("not-a-number");

    assertThat(service.isAccountSessionActive(11L, "token-123")).isFalse();
  }

  @Test
  void accountSessionIsInactiveWhenTheAllowlistEntryIsAbsent() {
    assertThat(service.isAccountSessionActive(11L, "token-123")).isFalse();
  }

  @Test
  void getAccountIdReadsTenantScopedHashedKeyFirst() {
    when(valueOperations.get("session:auth:tenant:7:" + sha256("token-123"))).thenReturn("11");

    Long accountId = service.getAccountId(7L, "token-123");

    assertThat(accountId).isEqualTo(11L);
  }

  @Test
  void getAccountIdUsesHashedTenantScopedKeyWithoutExposingRawToken() {
    String hashedKey = "session:auth:tenant:7:" + sha256("token-123");
    when(valueOperations.get(hashedKey)).thenReturn("11");

    Long accountId = service.getAccountId(7L, "token-123");

    assertThat(accountId).isEqualTo(11L);
    verify(valueOperations).get(hashedKey);
    assertThat(hashedKey).doesNotContain("token-123");
  }

  @Test
  void getAccountIdReturnsNullForMalformedStoredAccountId() {
    when(valueOperations.get("session:auth:tenant:7:" + sha256("token-123")))
        .thenReturn("not-a-number");

    Long accountId = service.getAccountId(7L, "token-123");

    assertThat(accountId).isNull();
  }

  @Test
  void getAccountIdReturnsNullForNonPositiveStoredAccountId() {
    when(valueOperations.get("session:auth:tenant:7:" + sha256("token-123"))).thenReturn("0");

    Long accountId = service.getAccountId(7L, "token-123");

    assertThat(accountId).isNull();
  }

  private static String sha256(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
