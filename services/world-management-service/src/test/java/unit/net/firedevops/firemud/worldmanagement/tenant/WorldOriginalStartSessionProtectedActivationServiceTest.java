package unit.net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionInput;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionEvidence;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementEvidence;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementInput;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceActivation;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionActivationTerminalEvidence;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceActivationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceActivationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionProtectedActivationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Mock-only ordering and retry tests; no authenticated Account or committed World DB is implied.
 */
class WorldOriginalStartSessionProtectedActivationServiceTest {
  private final WorldCanonicalInstanceActivationRepository repository =
      mock(WorldCanonicalInstanceActivationRepository.class);
  private final WorldCanonicalInstanceActivationService activation =
      mock(WorldCanonicalInstanceActivationService.class);
  private final AccountStartSessionActivationProtectionAcquisitionClient account =
      mock(AccountStartSessionActivationProtectionAcquisitionClient.class);
  private final WorldOriginalStartSessionProtectedActivationService service =
      new WorldOriginalStartSessionProtectedActivationService(
          repository, activation, account, "world-runtime");

  @AfterEach
  void clearTransactionState() {
    TransactionSynchronizationManager.clear();
  }

  @Test
  void exactHistoricalTerminalReturnsFirstReceiptWithoutFreshAccountAcquisition() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    var terminal = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    doNothing().when(input).requireTargetNamespace("world-runtime");
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceActivationRepository.ProtectedActivationReadback(
                    false, terminal)));

    assertThat(service.activate(input)).isSameAs(terminal);

    verifyNoInteractions(account, activation);
  }

  @Test
  void ordinaryHistoricalTerminalRetriesOnlyExactAccountSettlement() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    var terminal = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    var proof = mock(AccountStartSessionActivationProtectionEvidence.class);
    var settlement = mock(AccountStartSessionActivationProtectionSettlementClient.class);
    var id = UUID.randomUUID();
    when(terminal.accountProtectionEvidence()).thenReturn(proof);
    when(proof.accountProtectionId()).thenReturn(id);
    when(proof.accountProtectionFence()).thenReturn(7L);
    when(terminal.canonicalBytes()).thenReturn(new byte[] {1, 2, 3});
    when(terminal.outcome()).thenReturn(WorldCanonicalInstanceActivation.Outcome.COMMITTED);
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceActivationRepository.ProtectedActivationReadback(
                    false, terminal)));
    var ordinary =
        new WorldOriginalStartSessionProtectedActivationService(
            repository, activation, account, "world-runtime", settlement);
    when(settlement.settle(any()))
        .thenThrow(new IllegalStateException("response lost"))
        .thenAnswer(call -> {
          AccountStartSessionActivationProtectionSettlementInput exact = call.getArgument(0);
          return new AccountStartSessionActivationProtectionSettlementEvidence(
              exact.settlementRequestId(), terminal, Instant.EPOCH);
        });
    assertThatThrownBy(() -> ordinary.activate(input)).isInstanceOf(IllegalStateException.class);
    assertThat(ordinary.activate(input)).isSameAs(terminal);
    verifyNoInteractions(account, activation);
    var settled =
        org.mockito.ArgumentCaptor.forClass(
            AccountStartSessionActivationProtectionSettlementInput.class);
    verify(settlement, org.mockito.Mockito.times(2)).settle(settled.capture());
    assertThat(settled.getAllValues())
        .allSatisfy(exact -> {
          assertThat(exact.targetNamespace()).isEqualTo("world-runtime");
          assertThat(exact.accountProtectionId()).isEqualTo(id);
          assertThat(exact.accountProtectionFence()).isEqualTo(7L);
        });
  }

  @Test
  void ordinaryMismatchedSettlementNeverReturnsActivationSuccess() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    var terminal = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    var different = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    var proof = mock(AccountStartSessionActivationProtectionEvidence.class);
    var settlement = mock(AccountStartSessionActivationProtectionSettlementClient.class);
    when(terminal.accountProtectionEvidence()).thenReturn(proof);
    when(proof.accountProtectionId()).thenReturn(UUID.randomUUID());
    when(proof.accountProtectionFence()).thenReturn(7L);
    when(terminal.canonicalBytes()).thenReturn(new byte[] {1, 2, 3});
    when(different.canonicalBytes()).thenReturn(new byte[] {9});
    when(different.outcome()).thenReturn(WorldCanonicalInstanceActivation.Outcome.COMMITTED);
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceActivationRepository.ProtectedActivationReadback(
                    false, terminal)));
    when(settlement.settle(any()))
        .thenAnswer(call -> {
          AccountStartSessionActivationProtectionSettlementInput exact = call.getArgument(0);
          return new AccountStartSessionActivationProtectionSettlementEvidence(
              exact.settlementRequestId(), different, Instant.EPOCH);
        });
    var ordinary =
        new WorldOriginalStartSessionProtectedActivationService(
            repository, activation, account, "world-runtime", settlement);
    assertThatThrownBy(() -> ordinary.activate(input))
        .isInstanceOf(
            WorldOriginalStartSessionProtectedActivationService.PendingActivationException.class);
    verifyNoInteractions(account, activation);
  }

  @Test
  void existingPendingOperationNeverReacquiresOrRestarts() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    doNothing().when(input).requireTargetNamespace("world-runtime");
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceActivationRepository.ProtectedActivationReadback(
                    true, null)));

    assertThatThrownBy(() -> service.activate(input))
        .isInstanceOf(
            WorldOriginalStartSessionProtectedActivationService.PendingActivationException.class)
        .hasMessageContaining("cannot reacquire authority or restart");

    verifyNoInteractions(account, activation);
  }

  @Test
  void changedCallerIdentityConflictIsTerminalFirstAndDoesNotAcquireAccount() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    doNothing().when(input).requireTargetNamespace("world-runtime");
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenThrow(
            new WorldCanonicalInstanceActivationRepository.ActivationConflictException(
                "changed exact activation identity"));

    assertThatThrownBy(() -> service.activate(input))
        .isInstanceOf(WorldCanonicalInstanceActivationRepository.ActivationConflictException.class);

    verifyNoInteractions(account, activation);
  }

  @Test
  void ambientTransactionIsDeniedBeforeTerminalReadOrAccountAcquisition() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    TransactionSynchronizationManager.setActualTransactionActive(true);

    assertThatThrownBy(() -> service.activate(input))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("outside an ambient owner transaction");

    verifyNoInteractions(repository, account, activation);
  }

  @Test
  void absentOperationAcquiresAndComparesCompleteCallerBindingBeforeProtectedCas() {
    var input = matchingInput();
    var protection = matchingEvidence(input);
    var terminal = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    when(repository.readProtectedActivationByAcquisitionInput(input)).thenReturn(Optional.empty());
    when(account.acquire(input)).thenReturn(protection);
    when(activation.activateProtected(eq(protection), any()))
        .thenAnswer(call -> {
          WorldCanonicalInstanceActivationService.HeldActivationAuthority held =
              call.getArgument(1);
          held.requireHeld();
          held.close();
          assertThatThrownBy(held::requireHeld)
              .isInstanceOf(
                  WorldCanonicalInstanceActivationService.ActivationDeniedException.class);
          return terminal;
        });

    assertThat(service.activate(input)).isSameAs(terminal);

    verify(account).acquire(input);
    verify(activation).activateProtected(eq(protection), any());
    verify(repository).readProtectedActivationByAcquisitionInput(input);
  }

  @Test
  void accountReceiptChangingOriginalTupleIsDeniedBeforeWorldWrite() {
    var input = matchingInput();
    var protection = matchingEvidence(input);
    when(repository.readProtectedActivationByAcquisitionInput(input)).thenReturn(Optional.empty());
    when(account.acquire(input)).thenReturn(protection);
    when(protection.request().originalPostAuthorizationTupleBytes()).thenReturn(new byte[] {99});

    assertThatThrownBy(() -> service.activate(input))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("changed the exact original activation acquisition binding");

    verify(activation, never()).activateProtected(any(), any());
  }

  @Test
  void missingInstallationDeniesFreshActivationBeforeAcquiringAccountProtection() {
    var input = matchingInput();
    when(repository.readProtectedActivationByAcquisitionInput(input)).thenReturn(Optional.empty());
    var defaultDenied =
        new WorldOriginalStartSessionProtectedActivationService(
            repository,
            new WorldCanonicalInstanceActivationService(repository),
            account,
            "world-runtime");

    assertThatThrownBy(() -> defaultDenied.activate(input))
        .isInstanceOf(WorldCanonicalInstanceActivationService.ActivationDeniedException.class)
        .hasMessageContaining("current-installation registry is unavailable");

    verifyNoInteractions(account, activation);
    verify(repository, never()).readTerminalEvidence(any());
    verify(repository, never()).activateProtected(any(), any());
  }

  @Test
  void missingInstallationStillReplaysRetainedTerminalBeforeAcquiringAccountProtection() {
    var input = matchingInput();
    var terminal = mock(WorldOriginalStartSessionActivationTerminalEvidence.class);
    when(repository.readProtectedActivationByAcquisitionInput(input))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceActivationRepository.ProtectedActivationReadback(
                    false, terminal)));
    var defaultDenied =
        new WorldOriginalStartSessionProtectedActivationService(
            repository,
            new WorldCanonicalInstanceActivationService(repository),
            account,
            "world-runtime");

    assertThat(defaultDenied.activate(input)).isSameAs(terminal);

    verifyNoInteractions(account, activation);
    verify(repository, never()).readTerminalEvidence(any());
    verify(repository, never()).activateProtected(any(), any());
  }

  @Test
  void unavailableProtectedSourceRefusesBeforeAccountAcquisition() {
    var input = matchingInput();
    var instanceId = UUID.fromString("88888888-8888-4888-8888-888888888888");
    when(input.worldActivationRequest().canonicalGameInstanceId()).thenReturn(instanceId);
    when(repository.readProtectedActivationByAcquisitionInput(input)).thenReturn(Optional.empty());
    var registry = mock(WorldRuntimeInstallationRegistry.class);
    doThrow(new WorldRuntimeInstallationRegistry.RegistryUnavailableException("source unavailable"))
        .when(registry)
        .preflightLaunchOwners(instanceId);
    var composed =
        new WorldOriginalStartSessionProtectedActivationService(
            repository,
            new WorldCanonicalInstanceActivationService(repository, registry),
            account,
            "world-runtime");

    assertThatThrownBy(() -> composed.activate(input))
        .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
        .hasMessage("source unavailable");

    var order = inOrder(repository, registry);
    order.verify(repository).readProtectedActivationByAcquisitionInput(input);
    order.verify(registry).preflightLaunchOwners(instanceId);
    verifyNoInteractions(account);
    verify(repository, never()).activateProtected(any(), any());
  }

  private static AccountStartSessionActivationProtectionAcquisitionInput matchingInput() {
    var input = mock(AccountStartSessionActivationProtectionAcquisitionInput.class);
    var request = mock(WorldCanonicalInstanceActivation.Request.class);
    doNothing().when(input).requireTargetNamespace("world-runtime");
    when(input.originalPostAuthorizationTuple()).thenReturn(new byte[] {1, 2, 3});
    when(input.gameSessionOwnerMutationId())
        .thenReturn(UUID.fromString("11111111-1111-4111-8111-111111111111"));
    when(input.gameSessionOwnerAttemptId())
        .thenReturn(UUID.fromString("22222222-2222-4222-8222-222222222222"));
    when(input.gameSessionOwnerFence()).thenReturn(3L);
    when(input.worldActivationRequest()).thenReturn(request);
    when(request.activationRequestId())
        .thenReturn(UUID.fromString("33333333-3333-4333-8333-333333333333"));
    when(request.canonicalRequestBytes()).thenReturn(new byte[] {4, 5, 6});
    return input;
  }

  private static AccountStartSessionActivationProtectionEvidence matchingEvidence(
      AccountStartSessionActivationProtectionAcquisitionInput input) {
    var originalTuple = input.originalPostAuthorizationTuple();
    var ownerMutationId = input.gameSessionOwnerMutationId();
    var ownerAttemptId = input.gameSessionOwnerAttemptId();
    var ownerFence = input.gameSessionOwnerFence();
    var activationRequest = input.worldActivationRequest();
    var activationRequestId = activationRequest.activationRequestId();
    var activationRequestBytes = activationRequest.canonicalRequestBytes();
    var evidence =
        mock(
            AccountStartSessionActivationProtectionEvidence.class,
            org.mockito.Mockito.withSettings()
                .defaultAnswer(org.mockito.Mockito.RETURNS_DEEP_STUBS));
    when(evidence.request().originalPostAuthorizationTupleBytes()).thenReturn(originalTuple);
    when(evidence.request().gameSessionOwnerMutationId()).thenReturn(ownerMutationId);
    when(evidence.request().gameSessionOwnerAttemptId()).thenReturn(ownerAttemptId);
    when(evidence.request().gameSessionOwnerFence()).thenReturn(ownerFence);
    when(evidence
            .request()
            .originalTuple()
            .preAuthorizationTuple()
            .action()
            .scope()
            .targetNamespace())
        .thenReturn("world-runtime");
    when(evidence.request().worldActivationRequest().activationRequestId())
        .thenReturn(activationRequestId);
    when(evidence.request().worldActivationRequest().canonicalRequestBytes())
        .thenReturn(activationRequestBytes);
    when(evidence.canonicalBytes()).thenReturn(new byte[] {7, 8, 9});
    return evidence;
  }
}
