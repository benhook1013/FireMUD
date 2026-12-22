package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException;
import org.junit.jupiter.api.Test;

class InstalledInitialAccountBarrierObservationSourceTest {
  private static final String RESPONSE =
      """
      {"schema":"firemud-kind-initial-account-barrier-observation-response/v1",      "keyId":"kind_attestor","payloadBase64":"e30=","signatureBase64":"AQ=="}
      """;

  @Test
  void preservesExactBytesForTheExistingVerifier() {
    var observed = decode(RESPONSE);

    assertThat(observed.keyId()).isEqualTo("kind_attestor");
    assertThat(observed.payloadBytes()).containsExactly((byte) '{', (byte) '}');
    assertThat(observed.signatureBytes()).containsExactly((byte) 1);
  }

  @Test
  void refusesAnUnpinnedKeyFieldDuplicateFieldAndNoncanonicalBase64() {
    assertRejected(RESPONSE.replace("\"keyId\":", "\"publicKey\":\"AQ==\",\"keyId\":"));
    assertRejected(RESPONSE.replace("\"keyId\":", "\"keyId\":\"other\",\"keyId\":"));
    assertRejected(RESPONSE.replace("AQ==", "AQ"));
    assertRejected(RESPONSE + "{}");
  }

  private static void assertRejected(String response) {
    assertThatThrownBy(() -> decode(response)).isInstanceOf(ObservationUnavailableException.class);
  }

  private static CanonicalGameplayProtectedIncarnationReceiver.SignedObservation decode(
      String response) {
    return InstalledInitialAccountBarrierObservationSource.decodeResponse(
        response.getBytes(StandardCharsets.US_ASCII));
  }
}
