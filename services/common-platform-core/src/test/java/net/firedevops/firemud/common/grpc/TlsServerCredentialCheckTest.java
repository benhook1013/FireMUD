package net.firedevops.firemud.common.grpc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.time.Duration;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.ServerLeafKeyUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class TlsServerCredentialCheckTest {
  @Test
  void currentlyValidServerCredentialsAreAccepted(@TempDir Path directory) throws Exception {
    var credentials = credentials(directory, Duration.ofDays(-1), Duration.ofDays(1));
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
  }

  @Test
  void rejectsMismatchedServerPrivateKey(@TempDir Path directory) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcessWithLeafValidity(
            "test-ca",
            Duration.ofDays(-1),
            Duration.ofDays(1),
            new LoopbackMtlsTestPki.IdentitySpec("first", "spiffe://test/first", true),
            new LoopbackMtlsTestPki.IdentitySpec("second", "spiffe://test/second", true));
    var first = pki.clientProperties(directory, pki.identity("first"));
    var second = pki.clientProperties(directory, pki.identity("second"));
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(first.getCertChain()), Path.of(first.getPrivateKey())));
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(second.getCertChain()), Path.of(second.getPrivateKey())));

    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(first.getCertChain()), Path.of(second.getPrivateKey())));
    assertEquals(
        "TLS server certificate and private key are not a usable pair", failure.getMessage());
    assertNotNull(failure.getCause());
  }

  @Test
  void rejectsClientOnlyCredentialForServerAuthentication(@TempDir Path directory)
      throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcessWithLeafValidity(
            "test-ca",
            Duration.ofDays(-1),
            Duration.ofDays(1),
            new LoopbackMtlsTestPki.IdentitySpec("client", "spiffe://test/client", false));
    var identity = pki.identity("client");
    identity.certificate().checkValidity();
    assertEquals(
        java.util.List.of("1.3.6.1.5.5.7.3.2"), identity.certificate().getExtendedKeyUsage());
    var credentials = pki.clientProperties(directory, identity);

    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
    assertEquals(
        "TLS server certificate is not valid for server authentication", failure.getMessage());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void serverCredentialsOutsideValidityIntervalAreRejected(boolean future, @TempDir Path directory)
      throws Exception {
    var validFrom = Duration.ofDays(future ? 1 : -2);
    var validTo = Duration.ofDays(future ? 2 : -1);
    var credentials = credentials(directory, validFrom, validTo);

    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
    if (future) {
      assertInstanceOf(CertificateNotYetValidException.class, failure.getCause());
    } else {
      assertInstanceOf(CertificateExpiredException.class, failure.getCause());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void intermediateOutsideValidityIntervalIsRejected(boolean future, @TempDir Path directory)
      throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory,
            Duration.ofDays(future ? 1 : -2),
            Duration.ofDays(future ? 2 : -1),
            Duration.ofDays(3));
    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
    if (future) {
      assertInstanceOf(CertificateNotYetValidException.class, failure.getCause());
    } else {
      assertInstanceOf(CertificateExpiredException.class, failure.getCause());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void validLeafAndIntermediateAcceptIncludedSelfSignedRoot(
      boolean expiredRoot, @TempDir Path directory) throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory,
            Duration.ofDays(-1),
            Duration.ofDays(1),
            Duration.ofDays(expiredRoot ? -1 : 3));
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
  }

  @Test
  void misorderedCertificateChainIsRejectedBeforeListenerStartup(@TempDir Path directory)
      throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory, Duration.ofDays(-1), Duration.ofDays(1), Duration.ofDays(3));
    Path key = Path.of(credentials.getPrivateKey());
    Path ordered = Path.of(credentials.getCertChain());
    assertDoesNotThrow(() -> TlsServerCredentialCheck.requireUsable(ordered, key));
    String[] certificates = Files.readString(ordered).split("(?=-----BEGIN CERTIFICATE-----)");
    assertEquals(3, certificates.length);
    Path misordered =
        Files.writeString(
            directory.resolve("misordered.crt"),
            certificates[1] + certificates[0] + certificates[2]);

    SSLException failure =
        assertThrows(
            SSLException.class, () -> TlsServerCredentialCheck.requireUsable(misordered, key));
    assertEquals(
        "TLS server certificate and private key are not a usable pair", failure.getMessage());
    assertNotNull(failure.getCause());
  }

  @ParameterizedTest
  @EnumSource(
      value = ServerLeafKeyUsage.class,
      names = {"ABSENT", "SIGNATURE_ONLY"})
  void acceptsUnrestrictedOrSigningLeafKeyUsage(ServerLeafKeyUsage usage, @TempDir Path directory)
      throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory, Duration.ofDays(-1), Duration.ofDays(1), Duration.ofDays(3), usage, false);
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
  }

  @Test
  void rejectsCertificateSigningOnlyEvenWithServerAuth(@TempDir Path directory) throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory,
            Duration.ofDays(-1),
            Duration.ofDays(1),
            Duration.ofDays(3),
            ServerLeafKeyUsage.CERT_SIGN_ONLY,
            false);
    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
    assertEquals(
        "TLS server certificate is not valid for server authentication", failure.getMessage());
  }

  @Test
  void rejectsIssuerPrivateKeyEvenWhenItMatchesAnOrderedChain(@TempDir Path directory)
      throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            directory,
            Duration.ofDays(-1),
            Duration.ofDays(1),
            Duration.ofDays(3),
            ServerLeafKeyUsage.SIGNATURE_AND_ENCIPHERMENT,
            true);
    SSLException failure =
        assertThrows(
            SSLException.class,
            () ->
                TlsServerCredentialCheck.requireUsable(
                    Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
    assertEquals(
        "TLS server certificate and private key are not a usable pair", failure.getMessage());
    assertNotNull(failure.getCause());
  }

  private static CommonGrpcClientProperties credentials(
      Path directory, Duration validFrom, Duration validTo) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcessWithLeafValidity(
            "test-ca",
            validFrom,
            validTo,
            new LoopbackMtlsTestPki.IdentitySpec("server", "spiffe://test/server", true));
    return pki.clientProperties(directory, pki.identity("server"));
  }
}
