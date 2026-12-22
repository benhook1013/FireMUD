package net.firedevops.firemud.common.grpc;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.X509ExtendedTrustManager;
import org.junit.jupiter.api.Test;

class GrpcPodServerTrustManagerTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/dev/sa/game-session-service";

  @Test
  void requiresBothTheCurrentPodKeyAndItsWorkloadIdentityAfterStandardTrust() throws Exception {
    var ca = mock(X509ExtendedTrustManager.class);
    var engine = SSLContext.getDefault().createSSLEngine();
    var keys = KeyPairGenerator.getInstance("Ed25519");
    var expectedKey = keys.generateKeyPair().getPublic();
    var current = chain(WORKLOAD, expectedKey);
    var verifier = new GrpcPodServerTrustManager(ca, WORKLOAD, pin(expectedKey));
    verifier.checkServerTrusted(current, "Unknown", engine);
    verify(ca).checkServerTrusted(current, "Unknown", engine);

    var replacement = chain(WORKLOAD, keys.generateKeyPair().getPublic());
    assertThatThrownBy(() -> verifier.checkServerTrusted(replacement, "Unknown", engine))
        .isInstanceOf(CertificateException.class)
        .hasMessageContaining("exact Pod key");

    var differentNamespace =
        chain("spiffe://firemud/ns/other/sa/game-session-service", expectedKey);
    assertThatThrownBy(() -> verifier.checkServerTrusted(differentNamespace, "Unknown", engine))
        .isInstanceOf(CertificateException.class)
        .hasMessageContaining("exact workload identity");
  }

  @Test
  void aMatchingPodPinDoesNotOverrideOrdinaryServerTrust() throws Exception {
    var ca = mock(X509ExtendedTrustManager.class);
    var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
    var chain = chain(WORKLOAD, key);
    doThrow(new CertificateException("Untrusted CA")).when(ca).checkServerTrusted(chain, "Unknown");

    assertThatThrownBy(() ->
            new GrpcPodServerTrustManager(ca, WORKLOAD, pin(key))
                .checkServerTrusted(chain, "Unknown"))
        .isInstanceOf(CertificateException.class)
        .hasMessageContaining("Untrusted CA");
  }

  private static X509Certificate[] chain(String workload, PublicKey publicKey) throws Exception {
    var leaf = mock(X509Certificate.class);
    when(leaf.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, workload)));
    when(leaf.getPublicKey()).thenReturn(publicKey);
    return new X509Certificate[] {leaf};
  }

  private static String pin(PublicKey key) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded()));
  }
}
