package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.gamesession.logging.FailureCauses;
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
  void leaseExpiresDuringFirstAttemptAndOriginalFailureIsNotRetried() {
    var current = new AtomicBoolean(true);
    var failure = new IllegalStateException("private detail");

    assertThatThrownBy(() ->
            InstalledFixtureFinalAttempt.run(
                current::get,
                steps -> {
                  attempts.add("attempt");
                  steps.accept("original_source");
                  current.set(false);
                  throw failure;
                }))
        .isSameAs(failure);
    assertThat(attempts).hasSize(1);
  }

  @Test
  void originalScopeIsRetainedEvenBeforeProvisionalPreparationCompletes() {
    var attempt = InstalledFixtureOriginalNewCandidate.Attempt.create();
    var target = mock(CanonicalPlayableTarget.class);
    var otherTarget = mock(CanonicalPlayableTarget.class);
    var placement = CanonicalInitialPlayerLocationRequest.newBuilder().setSchemaVersion(3).build();
    var otherPlacement =
        placement.toBuilder().setCharacterUuid(UUID.randomUUID().toString()).build();
    var requestId = attempt.requestId();

    attempt.requireOriginalScope(target, placement);
    assertThat(attempt.matchesOriginalTarget(target)).isTrue();
    assertThat(attempt.matchesOriginalTarget(otherTarget)).isFalse();
    assertThatThrownBy(() -> attempt.requireOriginalScope(otherTarget, placement))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> attempt.requireOriginalScope(target, otherPlacement))
        .isInstanceOf(IllegalStateException.class);

    attempt.requireOriginalScope(target, placement.toBuilder().build());
    assertThat(attempt.requestId()).isEqualTo(requestId);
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

    assertThat(FailureCauses.of(failure))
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
