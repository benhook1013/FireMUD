package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The last exposure check is shared by both the newly committed and retained token. */
final class AccountConnectTokenExposureTest {
  private static final long FENCE = 12;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void refusesFenceChangedDuringFinalOwnerReadsWithoutReturningTheToken(boolean replayed) {
    var original = result(replayed);
    var current = new AtomicLong(FENCE);
    var readiness = mock(AccountConnectTokenReplayReadiness.class);
    when(readiness.requireOpenFence()).thenAnswer(ignored -> current.get());

    assertThatThrownBy(() ->
            AccountConnectTokenIssuanceOwner.finishExposure(
                original, FENCE, () -> current.incrementAndGet(), readiness))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            failure ->
                assertThat(failure.getCode()).isEqualTo("CONNECT_REPLAY_PROTECTION_UNAVAILABLE"));
    verify(readiness).requireOpenFence();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void returnsExactlyTheSameResultWhenTheOpeningIsCurrent(boolean replayed) {
    var original = result(replayed);
    var readiness = mock(AccountConnectTokenReplayReadiness.class);
    when(readiness.requireOpenFence()).thenReturn(FENCE);

    assertThat(
            AccountConnectTokenIssuanceOwner.finishExposure(original, FENCE, () -> {}, readiness))
        .isSameAs(original);
    verify(readiness).requireOpenFence();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closedOpeningRefusesEitherResult(boolean replayed) {
    var original = result(replayed);
    var readiness = mock(AccountConnectTokenReplayReadiness.class);
    var refusal =
        new AuthenticationException(
            "CONNECT_REPLAY_PROTECTION_UNAVAILABLE",
            "Browser connections are not open yet; retry later");
    when(readiness.requireOpenFence()).thenThrow(refusal);
    assertThatThrownBy(() ->
            AccountConnectTokenIssuanceOwner.finishExposure(original, FENCE, () -> {}, readiness))
        .isSameAs(refusal);
  }

  private static ConnectTokenResult result(boolean replayed) {
    return new ConnectTokenResult(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "production",
        "scope",
        "retained-token",
        "request",
        "2026-12-27T00:00:00Z",
        "2026-12-27T00:00:30Z",
        replayed);
  }
}
