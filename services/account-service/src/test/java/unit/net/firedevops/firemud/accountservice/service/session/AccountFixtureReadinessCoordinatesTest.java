package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.account.v1.ReadinessProbeCoordinates;
import net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.Invocation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ProbeExpectation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.accountservice.service.session.AccountMountedJwtSignerBundle.ProbeKind;
import org.junit.jupiter.api.Test;

class AccountFixtureReadinessCoordinatesTest {
  private static final UUID OPERATION = UUID.fromString("f324edcc-6267-4c9e-9fd1-ac9667448ebc");
  private static final UUID JTI = UUID.fromString("d21a16ce-29a5-4bb2-a27d-bb7a4684c6e2");

  @Test
  void bothClientsEncodeEveryExactAcceptCoordinateIncludingPresentSignerFence() {
    Invocation request = invocation("account-service", ProbeKind.CANARY, ProbeExpectation.ACCEPT);
    when(request.expectedActiveGeneration()).thenReturn(Optional.of("7"));
    when(request.expectedActiveKid()).thenReturn(Optional.of("active-key"));
    var expected =
        base("account-service")
            .setProbeKind(ReadinessProbeCoordinates.ProbeKind.CANARY)
            .setExpectedOutcome(ReadinessProbeCoordinates.ExpectedOutcome.ACCEPT)
            .setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.PRESENT)
            .setExpectedActiveGeneration("7")
            .setExpectedActiveKid("active-key")
            .build();
    var identity = ReadinessReceiverLocalIdentity.getDefaultInstance();
    var own = AccountFixtureOwnPodInvocationPort.request(request, identity);
    assertThat(own.getExactProbe().getExpectedCoordinates()).isEqualTo(expected);
    assertThat(own.getExactProbe().getProtectedLocalIdentity()).isEqualTo(identity);
    assertThat(own.getExactProbe().getCompactTokenSha256()).isEqualTo("compact-digest");
    assertThat(own.getCompactJwt()).isEqualTo("one.two.three");
    assertThat(AccountFixtureGameSessionReadinessClient.coordinates(request)).isEqualTo(expected);
  }

  @Test
  void gameSessionRetainsRepresentativeRejectionAndAbsentSignerFence() {
    var request =
        invocation(
            "game-session-service", ProbeKind.REPRESENTATIVE, ProbeExpectation.INAPPLICABLE_REJECT);
    var expected =
        base("game-session-service")
            .setProbeKind(ReadinessProbeCoordinates.ProbeKind.REPRESENTATIVE)
            .setExpectedOutcome(ReadinessProbeCoordinates.ExpectedOutcome.INAPPLICABLE_REJECT)
            .setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.ABSENT)
            .build();
    assertThat(AccountFixtureGameSessionReadinessClient.coordinates(request)).isEqualTo(expected);
    assertThrows(
        ReceiverUnavailableException.class,
        () ->
            AccountFixtureOwnPodInvocationPort.request(
                request, ReadinessReceiverLocalIdentity.getDefaultInstance()));
  }

  @Test
  void ownPodRejectsEitherWrongValidatorOrWrongExpectation() {
    var wrongValidator =
        invocation("game-session-service", ProbeKind.CANARY, ProbeExpectation.ACCEPT);
    var wrongOutcome =
        invocation("account-service", ProbeKind.CANARY, ProbeExpectation.INAPPLICABLE_REJECT);
    var identity = ReadinessReceiverLocalIdentity.getDefaultInstance();
    assertThrows(
        ReceiverUnavailableException.class,
        () -> AccountFixtureOwnPodInvocationPort.request(wrongValidator, identity));
    assertThrows(
        ReceiverUnavailableException.class,
        () -> AccountFixtureOwnPodInvocationPort.request(wrongOutcome, identity));
  }

  private static Invocation invocation(
      String validator, ProbeKind kind, ProbeExpectation expectation) {
    Invocation request = mock(Invocation.class);
    when(request.rotationOperationId()).thenReturn(OPERATION);
    when(request.operationDigest()).thenReturn("operation-digest");
    when(request.planDigest()).thenReturn("plan-digest");
    when(request.planVersion()).thenReturn(2);
    when(request.registryVersion()).thenReturn(1);
    when(request.validatorId()).thenReturn(validator);
    when(request.tokenProfile()).thenReturn("fixture-profile");
    when(request.audience()).thenReturn("fixture-audience");
    when(request.probeKind()).thenReturn(kind);
    when(request.expectation()).thenReturn(expectation);
    when(request.jti()).thenReturn(JTI);
    when(request.sourceEntryVersion()).thenReturn(9L);
    when(request.targetGeneration()).thenReturn("8");
    when(request.targetKid()).thenReturn("target-key");
    when(request.issuedAtEpochSecond()).thenReturn(100L);
    when(request.expiresAtEpochSecond()).thenReturn(120L);
    when(request.planExpiresAtEpochSecond()).thenReturn(140L);
    when(request.expectedActiveGeneration()).thenReturn(Optional.empty());
    when(request.expectedActiveKid()).thenReturn(Optional.empty());
    when(request.compactJwt()).thenReturn("one.two.three");
    when(request.compactTokenSha256()).thenReturn("compact-digest");
    return request;
  }

  private static ReadinessProbeCoordinates.Builder base(String validator) {
    return ReadinessProbeCoordinates.newBuilder()
        .setRotationOperationId(OPERATION.toString())
        .setOperationDigest("operation-digest")
        .setPlanDigest("plan-digest")
        .setPlanVersion(2)
        .setRegistryVersion(1)
        .setValidatorId(validator)
        .setTokenProfile("fixture-profile")
        .setAudience("fixture-audience")
        .setJti(JTI.toString())
        .setEntryVersion(9)
        .setTargetGeneration("8")
        .setTargetKid("target-key")
        .setIssuedAtEpochSeconds(100)
        .setExpiresAtEpochSeconds(120)
        .setPlanExpiresAtEpochSeconds(140);
  }
}
