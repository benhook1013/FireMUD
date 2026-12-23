package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InstalledFixtureFinalAttemptTest {
  private final List<String> attempts = new ArrayList<>();

  @ParameterizedTest
  @CsvSource({"0, true, 1", "1, true, 2", "1, false, 1", "2, true, 2"})
  void uncertainOriginalIsRepeatedAtMostOnceWhileItsLeaseIsCurrent(
      int failures, boolean leaseIsCurrent, int expectedAttempts) {
    var expected = new IllegalStateException("private detail");
    if (failures < expectedAttempts) {
      assertThat(finish(failures, leaseIsCurrent, expected)).isEqualTo("admitted");
    } else {
      assertThatThrownBy(() -> finish(failures, leaseIsCurrent, expected)).isSameAs(expected);
    }
    assertThat(attempts).hasSize(expectedAttempts);
  }

  @Test
  void capacityRefusalIsNeverRepeated() {
    var refusal =
        CapacityRefusedException.retainedAdmissionDenial(
            new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID()));

    assertThatThrownBy(() -> finish(1, true, refusal)).isSameAs(refusal);
    assertThat(attempts).hasSize(1);
  }

  @Test
  void loggedCausesNameTypesAndFramesWithoutMessages() {
    var failure = new IllegalStateException("secret", new IllegalArgumentException("token"));

    assertThat(InstalledFixtureFinalAttempt.causes(failure))
        .contains("IllegalStateException@InstalledFixtureFinalAttemptTest:")
        .contains("IllegalArgumentException@InstalledFixtureFinalAttemptTest:")
        .doesNotContain("secret", "token");
  }

  private String finish(int failures, boolean leaseIsCurrent, RuntimeException failure) {
    return InstalledFixtureFinalAttempt.run(
        () -> leaseIsCurrent,
        steps -> {
          attempts.add("attempt");
          steps.accept("original_source");
          if (attempts.size() <= failures) throw failure;
          return "admitted";
        });
  }
}
