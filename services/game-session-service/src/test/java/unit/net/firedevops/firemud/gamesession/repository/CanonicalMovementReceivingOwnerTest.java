package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CanonicalMovementReceivingOwnerTest {
  private static final String SESSION_DIGEST = "a".repeat(64);
  private static final String NAMESPACE = "dev";
  private static final UUID TRANSITION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID INSTANCE = UUID.randomUUID();
  private static final UUID REALM = UUID.randomUUID();
  private static final UUID REGION = UUID.randomUUID();
  private static final UUID CHARACTER = UUID.randomUUID();

  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository admissions =
      mock(CanonicalGameplayOriginalNewFinalAdmissionReadRepository.class);
  private final CanonicalMovementExecutor executor = mock(CanonicalMovementExecutor.class);
  private final GameLogicClient planner = mock(GameLogicClient.class);
  private final CanonicalWorldMovementClient world = mock(CanonicalWorldMovementClient.class);
  private final CanonicalMovementReceivingOwner receiver =
      new CanonicalMovementReceivingOwner(NAMESPACE, admissions, executor, planner, world);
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
    when(admissions.readMovementBinding(TRANSITION, NAMESPACE, SESSION_DIGEST)).thenReturn(binding);
    when(binding.identity()).thenReturn(identity);
    when(identity.accountId()).thenReturn(ACCOUNT);
    when(identity.tenantId()).thenReturn(TENANT);
    when(identity.gameInstanceId()).thenReturn(INSTANCE);
    when(identity.runtimeGameInstanceId()).thenReturn(17L);
    when(identity.playableStateNamespaceId()).thenReturn(REALM);
    when(identity.playableStateScope()).thenReturn("SHARED");
    when(identity.regionId()).thenReturn(REGION);
    when(identity.regionEpoch()).thenReturn(BigInteger.ONE);
    when(identity.characterId()).thenReturn(CHARACTER);
    when(binding.requirePlacementRequest())
        .thenReturn(CanonicalInitialPlayerLocationRequest.getDefaultInstance());
  }

  @Test
  void returnsWorldReceiptForSameAdmissionAndTick() {
    var command = durableCommand();
    var parsed = new TextCommand(TextCommandType.MOVE, List.of("north"), command.getCommandText());
    var receipt = new WorldReceipt(UUID.randomUUID(), SESSION_DIGEST, 50, 2);
    when(executor.executeAdmitted(
            binding, installation, "command-1", "north", NAMESPACE, planner, world))
        .thenAnswer(call -> {
          var plan = plan(3);
          assertThat(receiver.activeInstallation(plan)).containsSame(installation);
          assertThat(receiver.activeInstallation(plan(2))).isEmpty();
          return receipt;
        });

    assertThat(receiver.executeDurable(command, parsed, 3, installation)).isSameAs(receipt);
    assertThat(receiver.activeInstallation(plan(3))).isEmpty();
  }

  @Test
  void durableMoveCannotDispatchUnderAnUnrelatedAccount() {
    var command = durableCommand();
    command.setAccountUuid(UUID.randomUUID());
    var parsed = new TextCommand(TextCommandType.MOVE, List.of("north"), command.getCommandText());

    assertThatThrownBy(() -> receiver.executeDurable(command, parsed, 3, installation))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("route differs");
    verifyNoInteractions(executor, planner, world);
  }

  private GameplayCommand durableCommand() {
    var command = new GameplayCommand();
    command.setOriginalMoveTransitionId(TRANSITION);
    command.setOriginalMoveFinalSessionSha256(SESSION_DIGEST);
    command.setCommandId("command-1");
    command.setCommandName("MOVE");
    command.setCommandText("move north");
    command.setAccountUuid(ACCOUNT);
    command.setGameInstanceId(17L);
    command.setPlayableStateScope("SHARED");
    command.setRegionId(REGION.toString());
    command.setRegionEpoch(1L);
    return command;
  }

  private CanonicalMovementPlan plan(long fence) {
    return new CanonicalMovementPlan(
        TENANT, INSTANCE, REALM, "SHARED", CHARACTER, REGION, 1, fence, "command-1", 42, 1, 50);
  }

  @Test
  void rejectsStaleTickBeforeExecutingMove() {
    assertMoveRefused(2);
  }

  @Test
  void rejectsChangedPlacementFromTheSameTransition() {
    when(binding.requirePlacementRequest())
        .thenReturn(CanonicalInitialPlayerLocationRequest.newBuilder().setSchemaVersion(2).build());

    assertMoveRefused(3);
  }

  private void assertMoveRefused(long fence) {
    var command = durableCommand();
    var parsed = new TextCommand(TextCommandType.MOVE, List.of("north"), command.getCommandText());
    assertThatThrownBy(() -> receiver.executeDurable(command, parsed, fence, installation))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(executor, planner, world);
  }
}
