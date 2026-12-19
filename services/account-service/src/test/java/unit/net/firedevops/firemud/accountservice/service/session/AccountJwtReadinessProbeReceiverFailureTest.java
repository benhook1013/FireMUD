package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.DeliveryClaim;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeEntry;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ProbeState;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ReadinessProbePlan;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.Binding;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class AccountJwtReadinessProbeReceiverFailureTest {
  private static final Instant NOW = Instant.parse("2026-05-01T00:00:00Z");
  private static final UUID OPERATION = UUID.fromString("f324edcc-6267-4c9e-9fd1-ac9667448ebc");
  private final AccountJwtReadinessProbeRepository repository =
      mock(AccountJwtReadinessProbeRepository.class);
  private final TransactionTemplate transaction = mock(TransactionTemplate.class);
  private final AccountFixtureReadinessReceiverRouter receiver =
      mock(AccountFixtureReadinessReceiverRouter.class);
  private final Binding binding = mock(Binding.class);
  private final TrustFence fence = mock(TrustFence.class);
  private final DeliveryClaim claim = mock(DeliveryClaim.class);
  private final ReadinessProbePlan plan = mock(ReadinessProbePlan.class);
  private final ProbeEntry entry = mock(ProbeEntry.class);
  private final ReceiverUnavailableException primary = new ReceiverUnavailableException();
  private final AccountJwtReadinessProbeService service =
      new AccountJwtReadinessProbeService(repository, transaction, Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void setUp() {
    when(transaction.execute(any()))
        .thenAnswer(
            call -> {
              TransactionCallback<?> callback = call.getArgument(0);
              return callback.doInTransaction(new SimpleTransactionStatus());
            });
    when(repository.readCurrentPlan(binding, fence, OPERATION)).thenReturn(plan);
    when(repository.requireCurrentDeliveryClaim(binding, fence, plan, claim, NOW)).thenReturn(claim);
    when(plan.entries()).thenReturn(List.of(entry));
    when(entry.state()).thenReturn(ProbeState.PLANNED);
    when(entry.compactTokenSha256()).thenReturn(Optional.empty());
    when(entry.verificationReceipt()).thenReturn(Optional.empty());
    doThrow(primary).when(receiver).requireAvailable();
  }

  @Test
  void abortsTheOwnedUnstartedPlanAndPreservesTheReceiverFailure() {
    assertThat(deliver()).isSameAs(primary);
    verify(repository).requireCurrentDeliveryClaim(binding, fence, plan, claim, NOW);
    verify(repository).abortCurrent(binding, fence, OPERATION, NOW);
  }

  @Test
  void neverAbortsAfterAProbeHasBeenPinned() {
    when(entry.compactTokenSha256()).thenReturn(Optional.of("previously-pinned"));

    assertThat(deliver()).isSameAs(primary);
    verify(repository, never()).abortCurrent(binding, fence, OPERATION, NOW);
  }

  @Test
  void neverAbortsWhenTheCurrentClaimCannotBeRevalidated() {
    var stale = new IllegalStateException("claim changed");
    when(repository.requireCurrentDeliveryClaim(binding, fence, plan, claim, NOW)).thenThrow(stale);

    assertThat(deliver()).isSameAs(primary);
    assertThat(primary.getSuppressed()).containsExactly(stale);
    verify(repository, never()).abortCurrent(binding, fence, OPERATION, NOW);
  }

  @Test
  void preservesTheReceiverFailureWhenAbortFails() {
    var cleanup = new IllegalStateException("abort unavailable");
    when(repository.abortCurrent(binding, fence, OPERATION, NOW)).thenThrow(cleanup);

    assertThat(deliver()).isSameAs(primary);
    assertThat(primary.getSuppressed()).containsExactly(cleanup);
  }

  private ReceiverUnavailableException deliver() {
    return assertThrows(
        ReceiverUnavailableException.class,
        () -> service.issueProtectedFixturePlan(binding, fence, OPERATION, claim, receiver));
  }
}
