package net.firedevops.firemud.common.firstwalk;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.KeyManagerFactorySpi;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import net.firedevops.firemud.common.grpc.TlsServerCredentialCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The mounted workload certificate and key for every private listener and long-lived channel. Each
 * new handshake uses the pair that is mounted then, so a renewed certificate needs no restart. A
 * renewal that is not this workload's own usable pair is refused and the previous pair stays.
 */
final class FirstWalkWorkloadKeys extends X509ExtendedKeyManager {
  private static final Logger LOGGER = LoggerFactory.getLogger(FirstWalkWorkloadKeys.class);
  private static final char[] NO_PASSWORD = new char[0];
  private final Path certificate;
  private final Path privateKey;
  private final OwnLeaf ownLeaf;
  private volatile Pair newest;

  /** Every pair served so far, by the alias a handshake chose, until its certificate expires. */
  private final Map<String, Pair> served = new ConcurrentHashMap<>();

  /** Refuses a certificate that is not this workload's own. */
  @FunctionalInterface
  interface OwnLeaf {
    void require(X509Certificate leaf) throws GeneralSecurityException;
  }

  FirstWalkWorkloadKeys(Path certificate, Path privateKey, OwnLeaf ownLeaf)
      throws IOException, GeneralSecurityException {
    this.certificate = Objects.requireNonNull(certificate);
    this.privateKey = Objects.requireNonNull(privateKey);
    this.ownLeaf = Objects.requireNonNull(ownLeaf);
    newest = serve(load());
  }

  KeyManagerFactory factory() {
    var keys = new KeyManager[] {this};
    return new KeyManagerFactory(
        new KeyManagerFactorySpi() {
          @Override
          protected void engineInit(KeyStore store, char[] password) {
            throw new UnsupportedOperationException("The mounted pair is fixed");
          }

          @Override
          protected void engineInit(ManagerFactoryParameters parameters) {
            throw new UnsupportedOperationException("The mounted pair is fixed");
          }

          @Override
          protected KeyManager[] engineGetKeyManagers() {
            return keys.clone();
          }
        },
        null,
        "FirstWalkWorkload") {};
  }

  private Pair load() throws IOException, GeneralSecurityException {
    byte[] mounted = Files.readAllBytes(certificate);
    return TlsServerCredentialCheck.withUsableServerCredentials(
        certificate,
        privateKey,
        (key, chain) -> {
          try {
            // The check reads the file itself, so a renewal between the two reads is refused here
            // and loaded by the next handshake.
            var known =
                CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(mounted));
            if (!List.copyOf(known).equals(List.of(chain))) {
              throw new GeneralSecurityException("The certificate changed while it was read");
            }
            if (chain.length != 1) {
              throw new GeneralSecurityException("Exactly one certificate required");
            }
            ownLeaf.require(chain[0]);
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setKeyEntry("workload", key, NO_PASSWORD, chain);
            var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, NO_PASSWORD);
            return new Pair(
                "first-walk-"
                    + HexFormat.of()
                        .formatHex(
                            MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())),
                mounted,
                key,
                chain,
                (X509ExtendedKeyManager) factory.getKeyManagers()[0]);
          } catch (IOException | GeneralSecurityException invalid) {
            throw new javax.net.ssl.SSLException("Not this workload's own certificate", invalid);
          }
        });
  }

  /**
   * TLS asks for the key and the certificate separately after it chose an alias, so a pair stays
   * readable however many renewals follow. The alias is the certificate's own digest: going back to
   * an earlier certificate adds nothing, and only unexpired certificates are kept.
   */
  private Pair serve(Pair pair) {
    var now = new Date();
    served.values().removeIf(earlier -> earlier.chain()[0].getNotAfter().before(now));
    served.put(pair.alias(), pair);
    return pair;
  }

  /** The newest usable pair. */
  private Pair current() {
    var known = newest;
    if (unchanged(known)) return known;
    synchronized (this) {
      known = newest;
      if (unchanged(known)) return known;
      try {
        newest = serve(load());
        LOGGER.info("First-walk listeners and channels now use the renewed workload certificate");
        return newest;
      } catch (IOException | GeneralSecurityException | RuntimeException refused) {
        // The cause can quote key material, so only its type is logged.
        LOGGER.warn(
            "The mounted workload certificate was refused ({}); the previous one stays in use",
            refused.getClass().getSimpleName());
        return known;
      }
    }
  }

  private boolean unchanged(Pair pair) {
    try {
      return Arrays.equals(pair.mounted(), Files.readAllBytes(certificate));
    } catch (IOException unreadable) {
      return false;
    }
  }

  private static String chosen(Pair pair, String alias) {
    return alias == null ? null : pair.alias();
  }

  @Override
  public String chooseEngineServerAlias(String type, Principal[] issuers, SSLEngine engine) {
    var pair = current();
    return chosen(pair, pair.manager().chooseEngineServerAlias(type, issuers, engine));
  }

  @Override
  public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
    var pair = current();
    return chosen(pair, pair.manager().chooseEngineClientAlias(types, issuers, engine));
  }

  @Override
  public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
    var pair = current();
    return chosen(pair, pair.manager().chooseServerAlias(type, issuers, socket));
  }

  @Override
  public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
    var pair = current();
    return chosen(pair, pair.manager().chooseClientAlias(types, issuers, socket));
  }

  @Override
  public String[] getServerAliases(String type, Principal[] issuers) {
    var pair = current();
    return pair.manager().getServerAliases(type, issuers) == null
        ? null
        : new String[] {pair.alias()};
  }

  @Override
  public String[] getClientAliases(String type, Principal[] issuers) {
    var pair = current();
    return pair.manager().getClientAliases(type, issuers) == null
        ? null
        : new String[] {pair.alias()};
  }

  @Override
  public X509Certificate[] getCertificateChain(String alias) {
    var pair = alias == null ? null : served.get(alias);
    return pair == null ? null : pair.chain().clone();
  }

  @Override
  public PrivateKey getPrivateKey(String alias) {
    var pair = alias == null ? null : served.get(alias);
    return pair == null ? null : pair.key();
  }

  private record Pair(
      String alias,
      byte[] mounted,
      PrivateKey key,
      X509Certificate[] chain,
      X509ExtendedKeyManager manager) {}
}
