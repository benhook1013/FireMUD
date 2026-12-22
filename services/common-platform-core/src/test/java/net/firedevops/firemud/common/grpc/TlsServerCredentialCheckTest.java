package net.firedevops.firemud.common.grpc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.time.Duration;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlsServerCredentialCheckTest {
  @Test
  void currentlyValidServerCredentialsAreAccepted(@TempDir Path directory) throws Exception {
    var credentials = credentials(directory, Duration.ofDays(-1), Duration.ofDays(1));
    assertDoesNotThrow(() ->
        TlsServerCredentialCheck.requireUsable(
            Path.of(credentials.getCertChain()), Path.of(credentials.getPrivateKey())));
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
