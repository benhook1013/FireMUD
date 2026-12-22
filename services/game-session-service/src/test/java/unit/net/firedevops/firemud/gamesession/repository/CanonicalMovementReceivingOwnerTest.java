package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementReceivingOwner.AdmittedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CanonicalMovementReceivingOwnerTest {
  private static final String SESSION_DIGEST = "a".repeat(64);
  private static final String NAMESPACE = "dev";
  private static final UUID TRANSITION = UUID.randomUUID();

  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository admissions =
      mock(CanonicalGameplayOriginalNewFinalAdmissionReadRepository.class);
  private final CanonicalMovementExecutor executor = mock(CanonicalMovementExecutor.class);
  private final GameLogicClient planner = mock(GameLogicClient.class);
  private final CanonicalWorldMovementClient world = mock(CanonicalWorldMovementClient.class);
  private final CanonicalMovementReceivingOwner receiver =
      new CanonicalMovementReceivingOwner(NAMESPACE, admissions, executor, planner, world);
  private final Selector selector = mock(Selector.class);
  private final MovementBinding binding = mock(MovementBinding.class);
  private final CanonicalGameplayBindingIdentity identity =
      mock(CanonicalGameplayBindingIdentity.class);
  private final Installation installation = mock(Installation.class);

  @BeforeEach
  void configureCurrentAdmissionAndFence() {
    var status = mock(CanonicalGameplayRegionRuntimeStatus.class);
    when(status.executorFence()).thenReturn(BigInteger.valueOf(3));
    ReflectionTestUtils.setField(installation, "status", status);
    ReflectionTestUtils.setField(installation, "transitionId", TRANSITION);
    ReflectionTestUtils.setField(
        installation, "worldRequest", CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    when(selector.bindingDecisionId()).thenReturn(TRANSITION);
    when(admissions.readMovementBinding(selector, NAMESPACE, SESSION_DIGEST)).thenReturn(binding);
    when(binding.identity()).thenReturn(identity);
    when(binding.requirePlacementRequest())
        .thenReturn(CanonicalInitialPlayerLocationRequest.getDefaultInstance());
  }

  @Test
  void returnsWorldReceiptForSameAdmissionAndTick() {
    var command = new AdmittedMove(identity, "command-1", "north", 3);
    var receipt = new WorldReceipt(UUID.randomUUID(), SESSION_DIGEST, 50, 2);
    when(executor.executeAdmitted(
            binding, installation, "command-1", "north", NAMESPACE, planner, world))
        .thenReturn(receipt);

    assertThat(receiver.execute(selector, SESSION_DIGEST, command, installation)).isSameAs(receipt);
  }

  @Test
  void rejectsAnotherActorBeforeExecutingMove() {
    var wrongActor = mock(CanonicalGameplayBindingIdentity.class);
    assertMoveRefused(new AdmittedMove(wrongActor, "command-1", "north", 3));
  }

  @Test
  void rejectsStaleTickBeforeExecutingMove() {
    assertMoveRefused(new AdmittedMove(identity, "command-1", "north", 2));
  }

  @Test
  void rejectsChangedPlacementFromTheSameTransition() {
    when(binding.requirePlacementRequest())
        .thenReturn(CanonicalInitialPlayerLocationRequest.newBuilder().setSchemaVersion(2).build());

    assertMoveRefused(new AdmittedMove(identity, "command-1", "north", 3));
  }

  private void assertMoveRefused(AdmittedMove command) {
    assertThatThrownBy(() -> receiver.execute(selector, SESSION_DIGEST, command, installation))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(executor, planner, world);
  }
}
