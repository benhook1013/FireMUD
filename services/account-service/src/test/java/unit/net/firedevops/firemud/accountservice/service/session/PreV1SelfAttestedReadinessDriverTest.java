package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.DeliveryClaim;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ExpectedPod;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeEntry;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeState;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ReadinessProbePlan;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.Binding;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.GenerationPhase;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.GenerationRequest;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.PodTarget;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ProbeExpectation;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PreV1SelfAttestedReadinessDriverTest {
  @Test
  void expiredAllIssuedPlanOnlyCleansTheExactCurrentOperation() {
    var materializerTrust = mock(AccountJwtSignerMaterializerTrustBinding.class);
    var readinessTrust = mock(AccountJwtReadinessTrustBinding.class);
    var materializer = mock(AccountJwtSignerMaterializerTrustBinding.Binding.class);
    var binding = mock(Binding.class);
    String cluster = "11111111-1111-4111-8111-111111111111";
    String namespace = "22222222-2222-4222-8222-222222222222";
    String digest = "a".repeat(64);
    String revision = "trust-r1";
    var trust = new TrustFence(cluster, namespace, digest, revision);
    when(materializerTrust.current()).thenReturn(Optional.of(materializer));
    when(materializer.accountBinding()).thenReturn(binding);
    when(materializer.expectedClusterIncarnationUid()).thenReturn(cluster);
    when(materializer.expectedNamespaceUid()).thenReturn(namespace);
    when(materializer.bindingDigest()).thenReturn(digest);
    when(materializer.configRevision()).thenReturn(revision);
    when(readinessTrust.current())
        .thenReturn(Optional.of(mock(AccountJwtReadinessTrustBinding.Binding.class)));

    var operation = UUID.randomUUID();
    var request = mock(GenerationRequest.class);
    when(request.operationId()).thenReturn(operation);
    when(request.phase()).thenReturn(GenerationPhase.GENERATION_RECORDED);
    var transaction = mock(TransactionTemplate.class);
    when(transaction.execute(any())).thenReturn(request);
    var issued = mock(ProbeEntry.class);
    when(issued.state()).thenReturn(ProbeState.ISSUED);
    var plan = mock(ReadinessProbePlan.class);
    when(plan.operationId()).thenReturn(operation);
    long expiration = 1_800_000_000;
    when(plan.expiresAtEpochSecond()).thenReturn(expiration);
    when(plan.entries()).thenReturn(List.of(issued));
    var probes = mock(AccountJwtReadinessProbeService.class);
    when(probes.readCurrentPlan(binding, trust, operation)).thenReturn(plan);
    var repository = mock(AccountJwtReadinessProbeRepository.class);
    var driver =
        new PreV1SelfAttestedReadinessDriver(
            PreV1GateWaivers.enabledForTest(),
            materializerTrust,
            readinessTrust,
            mock(AccountJwtSignerDesiredStateRepository.class),
            repository,
            probes,
            transaction,
            Clock.fixed(Instant.ofEpochSecond(expiration), ZoneOffset.UTC));

    assertThat(driver.driveOnce()).isFalse();
    verify(probes).readCurrentPlan(binding, trust, operation);
    verify(probes).expireAndClean(binding, trust, operation);
    verifyNoMoreInteractions(probes);
    verifyNoInteractions(repository);
  }

  @Test
  void driverDoesNotRedeliverAfterIssuerReportsTerminalPlan() {
    var f = new RetryFixture();
    var planned = mock(ProbeEntry.class);
    var other = mock(ProbeEntry.class);
    var aborted = mock(ProbeEntry.class);
    when(planned.state()).thenReturn(ProbeState.PLANNED);
    when(other.state()).thenReturn(ProbeState.PLANNED);
    when(aborted.state()).thenReturn(ProbeState.ABORTED);
    when(aborted.verificationReceipt()).thenReturn(Optional.empty());
    var initial = f.plan(List.of(planned, other));
    var terminal = f.plan(List.of(aborted, aborted));
    // The issuer owns the durable cleanup; this mock proves only how the driver
    // handles the terminal plan it reads on the next pass.
    when(f.probes.readCurrentPlan(f.binding, f.trust, f.operation)).thenReturn(initial, terminal);
    var claim = mock(DeliveryClaim.class);
    when(claim.rotationOperationId()).thenReturn(f.operation);
    when(f.repository.claimSingleDelivery(
            eq(f.binding), eq(f.trust), same(initial), same(f.readiness), any(), eq(f.now)))
        .thenReturn(claim);
    when(f.probes.issueCurrentPlan(eq(f.binding), eq(f.trust), eq(f.operation), same(claim), any()))
        .thenThrow(new IllegalStateException("issuer quarantined delivery"));

    assertThat(f.driver.driveOnce()).isFalse();
    assertThat(f.driver.driveOnce()).isFalse();

    verify(f.repository)
        .claimSingleDelivery(
            eq(f.binding), eq(f.trust), same(initial), same(f.readiness), any(), eq(f.now));
    verifyNoMoreInteractions(f.repository);
    verify(f.probes, times(2)).readCurrentPlan(f.binding, f.trust, f.operation);
    verify(f.probes)
        .issueCurrentPlan(eq(f.binding), eq(f.trust), eq(f.operation), same(claim), any());
    verifyNoMoreInteractions(f.probes);
  }

  @Test
  void driverResumesAnAlreadyRetainedMixedPlanWithTheOriginalClaim() {
    var f = new RetryFixture();
    var firstPlanned = mock(ProbeEntry.class);
    var secondPlanned = mock(ProbeEntry.class);
    var firstIssued = mock(ProbeEntry.class);
    var secondIssued = mock(ProbeEntry.class);
    when(firstPlanned.state()).thenReturn(ProbeState.PLANNED);
    when(secondPlanned.state()).thenReturn(ProbeState.PLANNED);
    when(firstIssued.state()).thenReturn(ProbeState.ISSUED);
    when(secondIssued.state()).thenReturn(ProbeState.ISSUED);
    var initial = f.plan(List.of(firstPlanned, secondPlanned));
    var partiallyIssued = List.of(firstIssued, secondPlanned);
    var mixed = f.plan(partiallyIssued);
    when(f.probes.readCurrentPlan(f.binding, f.trust, f.operation)).thenReturn(initial, mixed);
    var claim = mock(DeliveryClaim.class);
    when(claim.rotationOperationId()).thenReturn(f.operation);
    when(f.repository.claimSingleDelivery(
            eq(f.binding), eq(f.trust), same(initial), same(f.readiness), any(), eq(f.now)))
        .thenReturn(claim);
    // Model an owner-retained resumable plan, not recovery from a callback failure.
    when(f.probes.issueCurrentPlan(eq(f.binding), eq(f.trust), eq(f.operation), same(claim), any()))
        .thenReturn(partiallyIssued, List.of(firstIssued, secondIssued));
    var firstPod = f.pod("127.0.0.2");
    var secondPod = f.pod("127.0.0.3");
    when(firstIssued.jti()).thenReturn(UUID.randomUUID());
    when(firstIssued.targetKid()).thenReturn("fixture-first");
    when(firstIssued.compactTokenSha256()).thenReturn(Optional.of("d".repeat(64)));
    when(secondIssued.jti()).thenReturn(UUID.randomUUID());
    when(secondIssued.targetKid()).thenReturn("fixture-second");
    when(secondIssued.compactTokenSha256()).thenReturn(Optional.of("e".repeat(64)));
    when(f.probes.readCurrentPendingPods(f.binding, f.trust, firstIssued))
        .thenReturn(List.of(firstPod), List.of());
    when(f.probes.readCurrentPendingPods(f.binding, f.trust, secondIssued))
        .thenReturn(List.of(secondPod));

    assertThat(f.driver.driveOnce()).isFalse();
    assertThat(f.driver.driveOnce()).isTrue();

    verify(f.repository)
        .claimSingleDelivery(
            eq(f.binding), eq(f.trust), same(initial), same(f.readiness), any(), eq(f.now));
    verifyNoMoreInteractions(f.repository);
    verify(f.probes, times(2))
        .issueCurrentPlan(eq(f.binding), eq(f.trust), eq(f.operation), same(claim), any());
    verify(f.probes)
        .recordPodAcceptance(
            eq(f.binding),
            eq(f.trust),
            same(firstIssued),
            same(firstPod),
            argThat(acceptance -> !acceptance.receiverAuthenticated()));
    verify(f.probes)
        .recordPodAcceptance(
            eq(f.binding), eq(f.trust), same(secondIssued), same(secondPod), any());
  }

  @Test
  void secondPassRecordsOnlyTheStillPendingPod() {
    var f = new RetryFixture();
    var issued = mock(ProbeEntry.class);
    when(issued.state()).thenReturn(ProbeState.ISSUED);
    when(issued.jti()).thenReturn(UUID.randomUUID());
    when(issued.targetKid()).thenReturn("fixture-key");
    when(issued.compactTokenSha256()).thenReturn(Optional.of("d".repeat(64)));
    var plan = f.plan(List.of(issued));
    when(f.probes.readCurrentPlan(f.binding, f.trust, f.operation)).thenReturn(plan);
    var podA = f.pod("127.0.0.2");
    var podB = f.pod("127.0.0.3");
    when(f.probes.readCurrentPendingPods(f.binding, f.trust, issued))
        .thenReturn(List.of(podA, podB), List.of(podB));
    when(f.probes.recordPodAcceptance(eq(f.binding), eq(f.trust), same(issued), same(podB), any()))
        .thenThrow(new IllegalStateException("interrupted before Pod B receipt"))
        .thenReturn(issued);

    assertThat(f.driver.driveOnce()).isFalse();
    assertThat(f.driver.driveOnce()).isTrue();

    verify(f.probes, times(2)).readCurrentPendingPods(f.binding, f.trust, issued);
    verify(f.probes)
        .recordPodAcceptance(eq(f.binding), eq(f.trust), same(issued), same(podA), any());
    verify(f.probes, times(2))
        .recordPodAcceptance(eq(f.binding), eq(f.trust), same(issued), same(podB), any());
    verifyNoInteractions(f.repository);
  }

  private static final class RetryFixture {
    private final Binding binding = mock(Binding.class);
    private final AccountJwtReadinessTrustBinding.Binding readiness =
        mock(AccountJwtReadinessTrustBinding.Binding.class);
    private final UUID operation = UUID.randomUUID();
    private final Instant now = Instant.ofEpochSecond(1_800_000_000);
    private final TrustFence trust =
        new TrustFence(
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
            "a".repeat(64),
            "trust-r1");
    private final AccountJwtReadinessProbeRepository repository =
        mock(AccountJwtReadinessProbeRepository.class);
    private final AccountJwtReadinessProbeService probes =
        mock(AccountJwtReadinessProbeService.class);
    private final PreV1SelfAttestedReadinessDriver driver;

    RetryFixture() {
      var materializerTrust = mock(AccountJwtSignerMaterializerTrustBinding.class);
      var readinessTrust = mock(AccountJwtReadinessTrustBinding.class);
      var materializer = mock(AccountJwtSignerMaterializerTrustBinding.Binding.class);
      var desiredState = mock(AccountJwtSignerDesiredStateRepository.class);
      var request = mock(GenerationRequest.class);
      var transaction = mock(TransactionTemplate.class);
      var status = mock(TransactionStatus.class);
      when(transaction.execute(any()))
          .thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0).doInTransaction(status));
      when(materializerTrust.current()).thenReturn(Optional.of(materializer));
      when(materializer.accountBinding()).thenReturn(binding);
      when(materializer.expectedClusterIncarnationUid())
          .thenReturn("11111111-1111-4111-8111-111111111111");
      when(materializer.expectedNamespaceUid()).thenReturn("22222222-2222-4222-8222-222222222222");
      when(materializer.bindingDigest()).thenReturn("a".repeat(64));
      when(materializer.configRevision()).thenReturn("trust-r1");
      when(readinessTrust.current()).thenReturn(Optional.of(readiness));
      when(readiness.expectedPeerUri()).thenReturn("spiffe://firemud/ns/dev/sa/account-service");
      when(readiness.peerSpkiSha256Pins()).thenReturn(List.of("b".repeat(64)));
      when(desiredState.readCurrentGenerationRequest(binding, trust)).thenReturn(request);
      when(request.operationId()).thenReturn(operation);
      when(request.phase()).thenReturn(GenerationPhase.GENERATION_RECORDED);
      driver =
          new PreV1SelfAttestedReadinessDriver(
              PreV1GateWaivers.enabledForTest(),
              materializerTrust,
              readinessTrust,
              desiredState,
              repository,
              probes,
              transaction,
              Clock.fixed(now, ZoneOffset.UTC));
    }

    ReadinessProbePlan plan(List<ProbeEntry> entries) {
      var plan = mock(ReadinessProbePlan.class);
      when(plan.operationId()).thenReturn(operation);
      when(plan.expiresAtEpochSecond()).thenReturn(now.getEpochSecond() + 60);
      when(plan.entries()).thenReturn(entries);
      return plan;
    }

    ExpectedPod pod(String ip) {
      var pod = mock(ExpectedPod.class);
      var target = mock(PodTarget.class);
      when(pod.target()).thenReturn(target);
      when(target.podUid()).thenReturn(UUID.randomUUID().toString());
      when(target.exactPodEndpoint())
          .thenReturn(Optional.of(URI.create("grpcs://" + ip + ":8443")));
      when(target.image()).thenReturn("validator@sha256:" + "a".repeat(64));
      when(target.verifierConfigSha256()).thenReturn("b".repeat(64));
      when(target.canonicalServiceUri())
          .thenReturn(Optional.of("spiffe://firemud/ns/dev/sa/gateway"));
      when(target.podLeafSpkiSha256()).thenReturn(Optional.of("c".repeat(64)));
      when(target.expectation()).thenReturn(ProbeExpectation.ACCEPT);
      return pod;
    }
  }
}
