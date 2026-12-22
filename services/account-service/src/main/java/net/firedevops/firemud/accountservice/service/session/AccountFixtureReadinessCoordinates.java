package net.firedevops.firemud.accountservice.service.session;

import net.firedevops.firemud.account.v1.ReadinessProbeCoordinates;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.Invocation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ProbeExpectation;
import net.firedevops.firemud.accountservice.service.session.AccountMountedJwtSignerBundle.ProbeKind;

/** Encodes the same exact readiness coordinates for both installed receiver clients. */
final class AccountFixtureReadinessCoordinates {
  private AccountFixtureReadinessCoordinates() {}

  static ReadinessProbeCoordinates encode(Invocation x) {
    var b =
        ReadinessProbeCoordinates.newBuilder()
            .setRotationOperationId(x.rotationOperationId().toString())
            .setOperationDigest(x.operationDigest())
            .setPlanDigest(x.planDigest())
            .setPlanVersion(x.planVersion())
            .setRegistryVersion(x.registryVersion())
            .setValidatorId(x.validatorId())
            .setTokenProfile(x.tokenProfile())
            .setAudience(x.audience())
            .setProbeKind(
                x.probeKind() == ProbeKind.CANARY
                    ? ReadinessProbeCoordinates.ProbeKind.CANARY
                    : ReadinessProbeCoordinates.ProbeKind.REPRESENTATIVE)
            .setExpectedOutcome(
                x.expectation() == ProbeExpectation.ACCEPT
                    ? ReadinessProbeCoordinates.ExpectedOutcome.ACCEPT
                    : ReadinessProbeCoordinates.ExpectedOutcome.INAPPLICABLE_REJECT)
            .setJti(x.jti().toString())
            .setEntryVersion(x.sourceEntryVersion())
            .setTargetGeneration(x.targetGeneration())
            .setTargetKid(x.targetKid())
            .setIssuedAtEpochSeconds(x.issuedAtEpochSecond())
            .setExpiresAtEpochSeconds(x.expiresAtEpochSecond())
            .setPlanExpiresAtEpochSeconds(x.planExpiresAtEpochSecond());
    if (x.expectedActiveGeneration().isPresent()) {
      b.setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.PRESENT)
          .setExpectedActiveGeneration(x.expectedActiveGeneration().orElseThrow())
          .setExpectedActiveKid(x.expectedActiveKid().orElseThrow());
    } else {
      b.setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.ABSENT);
    }
    return b.build();
  }
}
