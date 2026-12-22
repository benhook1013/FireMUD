package net.firedevops.firemud.common.grpc;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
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
    PemSslBundleProperties properties = new PemSslBundleProperties();
    PemSslBundleProperties.Store store = properties.getKeystore();
    store.setCertificate(certificateChain.toUri().toString());
    store.setPrivateKey(privateKey.toUri().toString());
    store.setVerifyKeys(true);
    List<String> extendedKeyUsage;
    boolean[] keyUsage;
    try {
      KeyStore keyStore =
          Objects.requireNonNull(PropertiesSslBundle.get(properties).getStores().getKeyStore());
      String alias = keyStore.aliases().nextElement();
      X509Certificate leaf = (X509Certificate) keyStore.getCertificate(alias);
      requireLeafKey((PrivateKey) keyStore.getKey(alias, null), leaf);
      leaf.checkValidity();
      var chain = Objects.requireNonNull(keyStore.getCertificateChain(alias));
      for (int index = 1; index < chain.length; index++) {
        X509Certificate link = (X509Certificate) chain[index];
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
