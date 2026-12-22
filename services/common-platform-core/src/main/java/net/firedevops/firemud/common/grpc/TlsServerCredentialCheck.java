package net.firedevops.firemud.common.grpc;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.SSLException;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;

/**
 * Checks that PEM server credentials can complete a handshake before a listener installs them.
 * Netty's JDK TLS provider builds a context from a mismatched key or a client-only certificate
 * without an error, so the failure would otherwise appear only at each handshake.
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
    try {
      KeyStore keyStore =
          Objects.requireNonNull(PropertiesSslBundle.get(properties).getStores().getKeyStore());
      X509Certificate leaf =
          (X509Certificate) keyStore.getCertificate(keyStore.aliases().nextElement());
      leaf.checkValidity();
      extendedKeyUsage = leaf.getExtendedKeyUsage();
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new SSLException("TLS server certificate and private key are not a usable pair", e);
    }
    // A certificate without the extension is valid for every purpose.
    if (extendedKeyUsage != null
        && !extendedKeyUsage.contains(SERVER_AUTH)
        && !extendedKeyUsage.contains(ANY_EXTENDED_KEY_USAGE)) {
      throw new SSLException("TLS server certificate is not valid for server authentication");
    }
  }
}
