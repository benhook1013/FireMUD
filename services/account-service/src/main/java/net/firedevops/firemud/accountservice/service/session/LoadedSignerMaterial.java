package net.firedevops.firemud.accountservice.service.session;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.springframework.boot.ssl.pem.PemContent;

/**
 * One mounted Account RSA key pair whose private and public halves were checked against each other.
 * Holding it gives no permission to sign: only an ACTIVE signer owner may do that.
 */
public record LoadedSignerMaterial(
    String kid, RSAPrivateCrtKey privateKey, RSAPublicKey publicKey) {
  private static final String MOUNT = "account-signer";
  private static final Pattern KID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  private static final int MIN_RSA_BITS = 3072;
  private static final int MAX_RSA_BITS = 16_384;
  private static final int MAX_PEM_BYTES = 8 * 1024;

  public LoadedSignerMaterial {
    if (!KID.matcher(Objects.requireNonNull(kid, "kid")).matches()) {
      throw new IllegalArgumentException("Account signer key ID is malformed");
    }
    Objects.requireNonNull(privateKey, "privateKey");
    Objects.requireNonNull(publicKey, "publicKey");
    int bits = publicKey.getModulus().bitLength();
    if (bits < MIN_RSA_BITS
        || bits > MAX_RSA_BITS
        || !publicKey.getPublicExponent().equals(BigInteger.valueOf(65537))
        || !privateKey.getModulus().equals(publicKey.getModulus())
        || !privateKey.getPublicExponent().equals(publicKey.getPublicExponent())) {
      throw new IllegalArgumentException("Account signer keys are not one RSA pair");
    }
  }

  /** Reads {@code account-signer/{kid,private.pem,public.pem}}. No failure carries file content. */
  static LoadedSignerMaterial load(FirstWalkWorkload workload) {
    byte[] pem = workload.file(MOUNT, "private.pem", MAX_PEM_BYTES);
    try {
      var kid = new String(workload.file(MOUNT, "kid", 64), StandardCharsets.US_ASCII);
      var content = PemContent.load(new ByteArrayInputStream(pem));
      if (!(content.getPrivateKey() instanceof RSAPrivateCrtKey privateKey)) {
        throw new IllegalArgumentException("Not an RSA key");
      }
      return new LoadedSignerMaterial(
          kid, privateKey, publicKey(workload.file(MOUNT, "public.pem", MAX_PEM_BYTES)));
    } catch (IOException | GeneralSecurityException | RuntimeException invalid) {
      throw FirstWalkWorkload.refused(MOUNT + " is not one mounted RSA signer");
    } finally {
      Arrays.fill(pem, (byte) 0);
    }
  }

  private static RSAPublicKey publicKey(byte[] pem) throws GeneralSecurityException {
    var text = new String(pem, StandardCharsets.US_ASCII).strip();
    var begin = "-----BEGIN PUBLIC KEY-----";
    var end = "-----END PUBLIC KEY-----";
    if (!text.startsWith(begin) || !text.endsWith(end)) {
      throw new GeneralSecurityException("Not a public key");
    }
    var der =
        Base64.getMimeDecoder()
            .decode(text.substring(begin.length(), text.length() - end.length()));
    return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
  }

  /** Never prints key material. */
  @Override
  public String toString() {
    return "LoadedSignerMaterial[kid=" + kid + "]";
  }
}
