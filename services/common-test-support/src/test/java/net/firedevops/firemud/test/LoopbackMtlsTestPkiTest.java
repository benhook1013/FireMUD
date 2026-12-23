package net.firedevops.firemud.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoopbackMtlsTestPkiTest {
  @Test
  void inProcessLeafWithoutWorkloadUriRetainsOnlyDnsAndIpNames() throws Exception {
    String uri = "spiffe://firemud/ns/test/sa/world-management-service";
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "no-uri-test",
            IdentitySpec.withoutWorkloadUri("without-uri", false),
            new IdentitySpec("with-uri", uri, false));
    requireNoUri(pki.identity("without-uri").certificate());
    assertThat(pki.identity("with-uri").certificate().getSubjectAlternativeNames())
        .contains(List.of(6, uri));
  }

  @Test
  void diskLeafWithoutWorkloadUriRetainsOnlyDnsAndIpNames(@TempDir Path directory)
      throws Exception {
    var pki =
        LoopbackMtlsTestPki.create(
            directory, "no-uri-test", IdentitySpec.withoutWorkloadUri("without-uri", false));
    requireNoUri(pki.identity("without-uri").certificate());
  }

  private static void requireNoUri(X509Certificate certificate) throws Exception {
    assertThat(certificate.getSubjectAlternativeNames())
        .containsExactlyInAnyOrder(List.of(2, "localhost"), List.of(7, "127.0.0.1"));
  }
}
