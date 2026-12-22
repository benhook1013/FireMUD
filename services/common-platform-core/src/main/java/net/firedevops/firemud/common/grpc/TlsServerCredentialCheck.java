package net.firedevops.firemud.common.grpc;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.SSLException;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;

/**
 * Checks local PEM server credential pairing, server purpose and presented certificate dates before
 * a listener installs them. This is not trust-path validation or a handshake proof. Netty's JDK TLS
 * provider builds a context from a mismatched key or a client-only certificate without an error, so
 * the failure would otherwise appear only at each handshake.
 */
public final class TlsServerCredentialCheck {
  private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
  private static final String ANY_EXTENDED_KEY_USAGE = "2.5.29.37.0";

  private TlsServerCredentialCheck() {}

  public static void requireUsable(Path certificateChain, Path privateKey) throws SSLException {
    withUsableServerCredentials(certificateChain, privateKey, (key, chain) -> null);
  }

  /** Builds a consumer from the exact parsed key and ordered chain that passed validation. */
  @FunctionalInterface
  public interface ValidatedCredentialsAction<T> {
    T apply(PrivateKey key, X509Certificate[] chain) throws SSLException;
  }

  /**
   * Loads and validates one credential snapshot, then passes those same objects to the consumer
   * without reopening either path. The consumer may use the key only to construct its context.
   */
  public static <T> T withUsableServerCredentials(
      Path certificateChain, Path privateKey, ValidatedCredentialsAction<T> action)
      throws SSLException {
    Objects.requireNonNull(action, "Validated credentials action required");
    PemSslBundleProperties properties = new PemSslBundleProperties();
    PemSslBundleProperties.Store store = properties.getKeystore();
    store.setCertificate(certificateChain.toUri().toString());
    store.setPrivateKey(privateKey.toUri().toString());
    store.setVerifyKeys(true);
    List<String> extendedKeyUsage;
    boolean[] keyUsage;
    PrivateKey key;
    X509Certificate[] chain;
    try {
      KeyStore keyStore =
          Objects.requireNonNull(PropertiesSslBundle.get(properties).getStores().getKeyStore());
      String alias = keyStore.aliases().nextElement();
      X509Certificate leaf = (X509Certificate) keyStore.getCertificate(alias);
      key = (PrivateKey) keyStore.getKey(alias, null);
      requireLeafKey(key, leaf);
      leaf.checkValidity();
      var certificates = Objects.requireNonNull(keyStore.getCertificateChain(alias));
      chain = Arrays.copyOf(certificates, certificates.length, X509Certificate[].class);
      if (chain.length == 0 || !leaf.equals(chain[0])) {
        throw new GeneralSecurityException("TLS server leaf differs from the presented chain");
      }
      for (int index = 1; index < chain.length; index++) {
        X509Certificate link = chain[index];
        if (index != chain.length - 1 || !isSelfSignedRoot(link)) {
          link.checkValidity();
        }
      }
      extendedKeyUsage = leaf.getExtendedKeyUsage();
      keyUsage = leaf.getKeyUsage();
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new SSLException("TLS server certificate and private key are not a usable pair", e);
    }
    // An absent usage extension is unrestricted; if present it must permit the TLS use.
    if (extendedKeyUsage != null
        && !extendedKeyUsage.contains(SERVER_AUTH)
        && !extendedKeyUsage.contains(ANY_EXTENDED_KEY_USAGE)) {
      throw new SSLException("TLS server certificate is not valid for server authentication");
    }
    // TLS 1.3 and the modern TLS 1.2 signing suites require digitalSignature (bit zero).
    if (keyUsage != null && (keyUsage.length == 0 || !keyUsage[0])) {
      throw new SSLException("TLS server certificate is not valid for server authentication");
    }
    return action.apply(key, chain);
  }

  private static void requireLeafKey(PrivateKey privateKey, X509Certificate leaf)
      throws GeneralSecurityException {
    // Match the algorithms already accepted by Spring Boot's PEM key verification, but verify
    // against the presented leaf rather than any certificate in the chain.
    String algorithm =
        switch (privateKey.getAlgorithm()) {
          case "RSA" -> "SHA256withRSA";
          case "DSA" -> "SHA256withDSA";
          case "EC" -> "SHA256withECDSA";
          case "EdDSA" -> "EdDSA";
          default -> throw new GeneralSecurityException("Unsupported TLS private key algorithm");
        };
    var signature = Signature.getInstance(algorithm);
    byte[] proof =
        "FireMUD TLS server leaf key check".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    signature.initSign(privateKey);
    signature.update(proof);
    byte[] signed = signature.sign();
    signature.initVerify(leaf.getPublicKey());
    signature.update(proof);
    if (!signature.verify(signed)) {
      throw new GeneralSecurityException("TLS server private key does not match leaf certificate");
    }
  }

  // An included self-signed CA at the end of the presented chain is not an intermediate.
  // This is only a classification for date checks, not trust-anchor selection or path validation.
  private static boolean isSelfSignedRoot(X509Certificate certificate) {
    if (certificate.getBasicConstraints() < 0
        || !certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
      return false;
    }
    try {
      certificate.verify(certificate.getPublicKey());
      return true;
    } catch (GeneralSecurityException e) {
      return false;
    }
  }
}
