package net.firedevops.firemud.common.config;

import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.SslVerifyMode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.core.env.Environment;

/** Immutable trust handoff for the private Coordination connections of installed Kind PLAY. */
public final class InstalledPlayCoordinationTls {
  private static final String FIRST_OPEN_ONLY = "installed-play-first-open-only";
  private static final Set<String> PROFILES =
      Set.of(
          "installed-play-kind",
          "dev",
          "local-fixture",
          "run-owned-kind-runtime-catalog",
          FIRST_OPEN_ONLY);
  private static final Pattern PEM =
      Pattern.compile(
          "\\A-----BEGIN CERTIFICATE-----\\r?\\n([A-Za-z0-9+/=\\r\\n]+)-----END CERTIFICATE-----\\r?\\n?\\z");
  private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");

  private InstalledPlayCoordinationTls() {}

  public static Optional<SslOptions> options(
      RedisURI uri, Environment environment, String caPemBase64, String expectedSha256) {
    Set<String> activeProfiles = Set.copyOf(Arrays.asList(environment.getActiveProfiles()));
    if (caPemBase64.isEmpty() && expectedSha256.isEmpty()) {
      if (activeProfiles.contains("installed-play-kind")
          || activeProfiles.contains(FIRST_OPEN_ONLY)) {
        throw rejected();
      }
      return Optional.empty();
    }
    if (!activeProfiles.contains("installed-play-kind")
        || !PROFILES.containsAll(activeProfiles)
        || (activeProfiles.contains(FIRST_OPEN_ONLY)
            && !"game-session-service".equals(environment.getProperty("spring.application.name")))
        || !"dev".equals(environment.getProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE"))
        || !uri.isSsl()
        || uri.isStartTls()
        || uri.getVerifyMode() != SslVerifyMode.FULL
        || !"redis-coord".equals(uri.getHost())
        || uri.getPort() != 6379
        || uri.getDatabase() != 0
        || caPemBase64.length() > 16_384
        || !SHA256.matcher(expectedSha256).matches()) {
      throw rejected();
    }
    try {
      return Optional.of(
          SslOptions.builder().trustManager(trustManager(caPemBase64, expectedSha256)).build());
    } catch (GeneralSecurityException | IOException | IllegalArgumentException failure) {
      throw rejected();
    }
  }

  private static TrustManagerFactory trustManager(String caPemBase64, String expectedSha256)
      throws GeneralSecurityException, IOException {
    byte[] pem = Base64.getDecoder().decode(caPemBase64);
    if (!caPemBase64.equals(Base64.getEncoder().encodeToString(pem))
        || !MessageDigest.isEqual(
            HexFormat.of().parseHex(expectedSha256),
            MessageDigest.getInstance("SHA-256").digest(pem))) {
      throw rejected();
    }
    var match = PEM.matcher(new String(pem, StandardCharsets.US_ASCII));
    if (!match.matches()) {
      throw rejected();
    }
    byte[] der = Base64.getDecoder().decode(match.group(1).replace("\r", "").replace("\n", ""));
    var ca =
        (X509Certificate)
            CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    boolean[] keyUsage = ca.getKeyUsage();
    if (!Arrays.equals(der, ca.getEncoded())
        || ca.getBasicConstraints() < 0
        || !ca.getSubjectX500Principal().equals(ca.getIssuerX500Principal())
        || (keyUsage != null && (keyUsage.length < 6 || !keyUsage[5]))) {
      throw rejected();
    }
    ca.checkValidity();
    ca.verify(ca.getPublicKey());

    KeyStore trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    trust.setCertificateEntry("coordination-ca", ca);
    TrustManagerFactory manager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    manager.init(trust);
    return manager;
  }

  private static IllegalArgumentException rejected() {
    return new IllegalArgumentException("Installed PLAY Coordination CA trust is invalid");
  }
}
