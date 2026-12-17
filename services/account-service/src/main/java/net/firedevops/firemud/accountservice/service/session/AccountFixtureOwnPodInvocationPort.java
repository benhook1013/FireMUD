package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import java.util.function.Function;
import net.firedevops.firemud.account.v1.GetCurrentReadinessProbeOwnerRequest;
import net.firedevops.firemud.account.v1.ReadinessProbeCoordinates;
import net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity;
import net.firedevops.firemud.account.v1.ReceiveOwnPodReadinessProbeRequest;
import net.firedevops.firemud.accountservice.service.session.AccountMountedJwtSignerBundle.ProbeKind;

/** Explicit fixture adapter; never constructs an acceptance without the authenticated RPC. */
final class AccountFixtureOwnPodInvocationPort extends AccountJwtReadinessReceiverInvocationPort {
  private final AccountFixtureOwnPodReadinessClient client;
  private final Runnable qualifiedInstallerPreflight;
  private final Function<PodTarget, ReadinessReceiverLocalIdentity> protectedMetadata;

  AccountFixtureOwnPodInvocationPort(
      AccountFixtureOwnPodReadinessClient client,
      Runnable qualifiedInstallerPreflight,
      Function<PodTarget, ReadinessReceiverLocalIdentity> protectedMetadata) {
    this.client = Objects.requireNonNull(client);
    this.qualifiedInstallerPreflight = Objects.requireNonNull(qualifiedInstallerPreflight);
    this.protectedMetadata = Objects.requireNonNull(protectedMetadata);
  }

  @Override
  public void requireAvailable() {
    qualifiedInstallerPreflight.run();
  }

  @Override
  public AuthenticatedAcceptance invoke(Invocation invocation) {
    requireAvailable();
    PodTarget target = invocation.target();
    target.requireRoutablePodIdentity();
    var wire = request(invocation, Objects.requireNonNull(protectedMetadata.apply(target)));
    var result = client.receive(target, wire);
    var pod = result.getVerifiedOwner().getCurrentPodTarget();
    return authenticatedAcceptance(
        pod.getPodUid(),
        pod.getDirectPodEndpoint(),
        pod.getImage(),
        pod.getVerifierConfigSha256(),
        pod.getCanonicalServiceUri(),
        pod.getServerLeafSpkiSha256(),
        invocation.jti(),
        result.getVerifiedOwner().getCompactTokenSha256(),
        result.getVerifiedKid(),
        ProbeExpectation.ACCEPT,
        result.getObservedAtEpochSeconds());
  }

  static ReceiveOwnPodReadinessProbeRequest request(
      Invocation invocation, ReadinessReceiverLocalIdentity identity) {
    if (!"account-service".equals(invocation.validatorId())
        || invocation.expectation() != ProbeExpectation.ACCEPT) {
      throw new ReceiverUnavailableException();
    }
    var coordinates =
        ReadinessProbeCoordinates.newBuilder()
            .setRotationOperationId(invocation.rotationOperationId().toString())
            .setOperationDigest(invocation.operationDigest())
            .setPlanDigest(invocation.planDigest())
            .setPlanVersion(invocation.planVersion())
            .setRegistryVersion(invocation.registryVersion())
            .setValidatorId(invocation.validatorId())
            .setTokenProfile(invocation.tokenProfile())
            .setAudience(invocation.audience())
            .setProbeKind(
                invocation.probeKind() == ProbeKind.CANARY
                    ? ReadinessProbeCoordinates.ProbeKind.CANARY
                    : ReadinessProbeCoordinates.ProbeKind.REPRESENTATIVE)
            .setExpectedOutcome(ReadinessProbeCoordinates.ExpectedOutcome.ACCEPT)
            .setJti(invocation.jti().toString())
            .setEntryVersion(invocation.sourceEntryVersion())
            .setTargetGeneration(invocation.targetGeneration())
            .setTargetKid(invocation.targetKid())
            .setIssuedAtEpochSeconds(invocation.issuedAtEpochSecond())
            .setExpiresAtEpochSeconds(invocation.expiresAtEpochSecond())
            .setPlanExpiresAtEpochSeconds(invocation.planExpiresAtEpochSecond());
    invocation
        .expectedActiveGeneration()
        .ifPresentOrElse(
            generation ->
                coordinates
                    .setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.PRESENT)
                    .setExpectedActiveGeneration(generation)
                    .setExpectedActiveKid(invocation.expectedActiveKid().orElseThrow()),
            () ->
                coordinates.setExpectedActiveState(
                    ReadinessProbeCoordinates.ExpectedActiveState.ABSENT));
    return ReceiveOwnPodReadinessProbeRequest.newBuilder()
        .setExactProbe(
            GetCurrentReadinessProbeOwnerRequest.newBuilder()
                .setSchemaVersion(1)
                .setExpectedCoordinates(coordinates)
                .setCompactTokenSha256(invocation.compactTokenSha256())
                .setProtectedLocalIdentity(identity))
        .setCompactJwt(invocation.compactJwt())
        .build();
  }
}
