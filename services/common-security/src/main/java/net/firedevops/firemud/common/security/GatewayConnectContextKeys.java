package net.firedevops.firemud.common.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.EncodedKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewaySigningKey;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewayVerificationKeySource;

/**
 * Reads Gateway's dedicated connect-context key pair from mounted PEM. The key id is the public
 * key's own SHA-256, so the two sides cannot disagree about which key an id names.
 */
public final class GatewayConnectContextKeys {
  private GatewayConnectContextKeys() {}

  /** Gateway's side. {@code pkcs8Pem} is wiped. */
  public static GatewaySigningKey signingKey(byte[] pkcs8Pem) {
    byte[] encoded = null;
    try {
      encoded = pem(pkcs8Pem, "PRIVATE KEY");
      var keys = KeyFactory.getInstance("RSA");
      EncodedKeySpec spec = new PKCS8EncodedKeySpec(encoded);
      if (!(keys.generatePrivate(spec) instanceof RSAPrivateCrtKey key)) throw invalid();
      var publicKey =
          (RSAPublicKey)
              keys.generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
      return new GatewaySigningKey(keyId(publicKey), key);
    } catch (GeneralSecurityException | IllegalArgumentException malformed) {
      // The cause can quote key material.
      throw invalid();
    } finally {
      Arrays.fill(pkcs8Pem, (byte) 0);
      if (encoded != null) Arrays.fill(encoded, (byte) 0);
    }
  }

  /** Game Session's side: exactly one trusted Gateway public key. */
  public static GatewayVerificationKeySource verificationKey(byte[] publicPem) {
    try {
      var key =
          (RSAPublicKey)
              KeyFactory.getInstance("RSA")
                  .generatePublic(new X509EncodedKeySpec(pem(publicPem, "PUBLIC KEY")));
      var trusted = keyId(key);
      return keyId -> trusted.equals(keyId) ? key : null;
    } catch (GeneralSecurityException | IllegalArgumentException malformed) {
      throw invalid();
    }
  }

  public static String keyId(RSAPublicKey key) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.getEncoded()));
    } catch (GeneralSecurityException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static byte[] pem(byte[] bytes, String type) {
    String text = new String(bytes, StandardCharsets.US_ASCII).strip();
    String begin = "-----BEGIN " + type + "-----";
    String end = "-----END " + type + "-----";
    if (!text.startsWith(begin) || !text.endsWith(end)) throw invalid();
    String body = text.substring(begin.length(), text.length() - end.length());
    return Base64.getDecoder().decode(body.replaceAll("[\r\n]", ""));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("One Gateway connect-context RSA PEM key required");
  }
}
