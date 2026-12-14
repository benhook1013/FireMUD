package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeEntry;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeState;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ReadinessProbePlan;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.Binding;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.GenerationPhase;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.GenerationRequest;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.junit.jupiter.api.Test;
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
}
