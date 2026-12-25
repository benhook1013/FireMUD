package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GameplayConnectTokenTest {
  private static final long ISSUED_AT = 1_800_000_000L;
  private static final long EXPIRES_AT = ISSUED_AT + GameplayConnectToken.MAX_LIFETIME_SECONDS;
  private static KeyPair keys;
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
    String input =
        GameplayConnectToken.signingInput(
            "account-key", GameplayConnectToken.claims(source, ISSUED_AT));
    var signer = Signature.getInstance("SHA256withRSA");
    signer.initSign(keys.getPrivate());
    signer.update(input.getBytes(StandardCharsets.US_ASCII));
    token = GameplayConnectToken.compact(input, signer.sign());
  }

  @Test
  void aTokenEndsExactlyAtItsExpiryPlusTheSkew() {
    long end = EXPIRES_AT * 1_000L + 5_000L;

    assertThat(verify(ignored -> (RSAPublicKey) keys.getPublic(), end - 1L).issuedAtSeconds())
        .isEqualTo(ISSUED_AT);
    assertThatThrownBy(() -> verify(ignored -> (RSAPublicKey) keys.getPublic(), end))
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

  private static GameplayConnectToken.Verified verify(
      Function<String, RSAPublicKey> accountKeys, long nowMillis) {
    return GameplayConnectToken.verify(token, accountKeys, nowMillis, 5_000);
  }
}
