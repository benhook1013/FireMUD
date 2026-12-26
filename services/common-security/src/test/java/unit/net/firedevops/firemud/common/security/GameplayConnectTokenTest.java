package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GameplayConnectTokenTest {
  private static final long ISSUED_AT = 1_800_000_000L;
  private static final long EXPIRES_AT = ISSUED_AT + GameplayConnectToken.MAX_LIFETIME_SECONDS;
  private static KeyPair keys;
  private static final Function<String, RSAPublicKey> KEY =
      ignored -> (RSAPublicKey) keys.getPublic();
  private static Map<String, Object> claims;
  private static String token;

  @BeforeAll
  static void sign() throws Exception {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2_048);
    keys = generator.generateKeyPair();
    UUID tenant = UUID.randomUUID();
    var versions = Map.of(tenant.toString(), "1");
    var source =
        new GameplayConnectSource(
            UUID.randomUUID(),
            tenant,
            UUID.randomUUID(),
            "world",
            "production",
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            "1",
            "1",
            "scope",
            "request-1",
            new AuthorityTuple("1", "1", versions, versions, List.of(), null, Map.of()),
            versions,
            UUID.randomUUID().toString(),
            "1",
            null,
            null,
            EXPIRES_AT);
    claims = GameplayConnectToken.claims(source, ISSUED_AT);
    token = signed(claims);
  }

  @Test
  void aTokenEndsExactlyAtItsExpiryPlusTheSkew() {
    long end = EXPIRES_AT * 1_000L + 5_000L;

    assertThat(verify(KEY, end - 1L).issuedAtSeconds()).isEqualTo(ISSUED_AT);
    assertThatThrownBy(() -> verify(KEY, end))
        .isInstanceOf(GameplayConnectToken.ExpiredException.class);
  }

  @Test
  void onlyAFaultOfTheTokenIsReportedAsOne() {
    for (RuntimeException source :
        List.of(
            new AccountPublicJwksCache.SourceUnavailableException(),
            new AccountPublicJwksCache.SourcePreparedDenyException(),
            new AccountPublicJwksCache.SourceCustodyRejectedException(),
            new AccountPublicJwksCache.InvalidJwksException())) {
      assertThatThrownBy(() ->
              verify(
                  ignored -> {
                    throw source;
                  },
                  ISSUED_AT * 1_000L))
          .isSameAs(source);
    }
    assertThatThrownBy(() -> verify(ignored -> null, ISSUED_AT * 1_000L))
        .isInstanceOf(GameplayConnectToken.RejectedException.class);
  }

  @Test
  void anotherSignatureOrAnyOtherClaimSetIsRejected() throws Exception {
    int signature = token.lastIndexOf('.') + 1;
    char first = token.charAt(signature);
    assertRejected(
        token.substring(0, signature)
            + (first == 'A' ? 'B' : 'A')
            + token.substring(signature + 1));
    for (var changed :
        List.<Consumer<Map<String, Object>>>of(
            value -> value.remove("requestId"),
            value -> value.put("scope", "admin"),
            value -> value.put("iss", "someone-else"),
            value -> value.put("aud", "firemud"))) {
      var other = new HashMap<>(claims);
      changed.accept(other);
      assertRejected(signed(other));
    }
    assertThat(GameplayConnectToken.verify(signed(claims), KEY, ISSUED_AT * 1_000L, 0)).isNotNull();
  }

  private static void assertRejected(String compact) {
    assertThatThrownBy(() -> GameplayConnectToken.verify(compact, KEY, ISSUED_AT * 1_000L, 0))
        .isInstanceOf(GameplayConnectToken.RejectedException.class);
  }

  private static String signed(Map<String, Object> payload) throws Exception {
    String input = GameplayConnectToken.signingInput("account-key", payload);
    var signer = Signature.getInstance("SHA256withRSA");
    signer.initSign(keys.getPrivate());
    signer.update(input.getBytes(StandardCharsets.US_ASCII));
    return GameplayConnectToken.compact(input, signer.sign());
  }

  private static GameplayConnectToken.Verified verify(
      Function<String, RSAPublicKey> accountKeys, long nowMillis) {
    return GameplayConnectToken.verify(token, accountKeys, nowMillis, 5_000);
  }
}
