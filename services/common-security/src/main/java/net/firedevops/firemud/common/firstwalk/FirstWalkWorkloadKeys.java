package net.firedevops.firemud.common.firstwalk;

import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Objects;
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
  private volatile Generations generations;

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
    generations = new Generations(load(1), null);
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

  private Generation load(long number) throws IOException, GeneralSecurityException {
    byte[] mounted = Files.readAllBytes(certificate);
    return TlsServerCredentialCheck.withUsableServerCredentials(
        certificate,
        privateKey,
        (key, chain) -> {
          try {
            if (chain.length != 1) {
              throw new GeneralSecurityException("Exactly one certificate required");
            }
            ownLeaf.require(chain[0]);
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setKeyEntry("workload", key, NO_PASSWORD, chain);
            var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, NO_PASSWORD);
            return new Generation(
                "first-walk-" + number,
                number,
                mounted,
                key,
                chain,
                (X509ExtendedKeyManager) factory.getKeyManagers()[0]);
          } catch (IOException | GeneralSecurityException invalid) {
            throw new javax.net.ssl.SSLException("Not this workload's own certificate", invalid);
          }
        });
  }

  /** The newest usable pair; the one before it stays readable for handshakes that chose it. */
  private Generation current() {
    var known = generations;
    if (unchanged(known.newest())) return known.newest();
    synchronized (this) {
      known = generations;
      if (unchanged(known.newest())) return known.newest();
      try {
        var renewed = load(known.newest().number() + 1);
        generations = new Generations(renewed, known.newest());
        LOGGER.info("First-walk listeners and channels now use the renewed workload certificate");
        return renewed;
      } catch (IOException | GeneralSecurityException | RuntimeException refused) {
        // The cause can quote key material, so only its type is logged.
        LOGGER.warn(
            "The mounted workload certificate was refused ({}); the previous one stays in use",
            refused.getClass().getSimpleName());
        return known.newest();
      }
    }
  }

  private boolean unchanged(Generation generation) {
    try {
      return Arrays.equals(generation.mounted(), Files.readAllBytes(certificate));
    } catch (IOException unreadable) {
      return false;
    }
  }

  private Generation named(String alias) {
    var known = generations;
    if (known.newest().alias().equals(alias)) return known.newest();
    var previous = known.previous();
    return previous != null && previous.alias().equals(alias) ? previous : null;
  }

  private static String chosen(Generation generation, String alias) {
    return alias == null ? null : generation.alias();
  }

  @Override
  public String chooseEngineServerAlias(String type, Principal[] issuers, SSLEngine engine) {
    var generation = current();
    return chosen(generation, generation.manager().chooseEngineServerAlias(type, issuers, engine));
  }

  @Override
  public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
    var generation = current();
    return chosen(generation, generation.manager().chooseEngineClientAlias(types, issuers, engine));
  }

  @Override
  public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
    var generation = current();
    return chosen(generation, generation.manager().chooseServerAlias(type, issuers, socket));
  }

  @Override
  public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
    var generation = current();
    return chosen(generation, generation.manager().chooseClientAlias(types, issuers, socket));
  }

  @Override
  public String[] getServerAliases(String type, Principal[] issuers) {
    var generation = current();
    return generation.manager().getServerAliases(type, issuers) == null
        ? null
        : new String[] {generation.alias()};
  }

  @Override
  public String[] getClientAliases(String type, Principal[] issuers) {
    var generation = current();
    return generation.manager().getClientAliases(type, issuers) == null
        ? null
        : new String[] {generation.alias()};
  }

  @Override
  public X509Certificate[] getCertificateChain(String alias) {
    var generation = named(alias);
    return generation == null ? null : generation.chain().clone();
  }

  @Override
  public PrivateKey getPrivateKey(String alias) {
    var generation = named(alias);
    return generation == null ? null : generation.key();
  }

  private record Generations(Generation newest, Generation previous) {}

  private record Generation(
      String alias,
      long number,
      byte[] mounted,
      PrivateKey key,
      X509Certificate[] chain,
      X509ExtendedKeyManager manager) {}
}
