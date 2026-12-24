package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Ledger;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Snapshot;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.CommandActor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.Root;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

  @Test
  void ordinaryAdmissionRefusalUsesTheOriginalMovementBudgetBeforeDispatch() {
    var command = durableCommand();
    command.setId(9L);
    command.setSourceType("PLAYER");
    var parser = mock(TextCommandParser.class);
    when(parser.parse(command.getCommandText()))
        .thenReturn(
            new TextCommand(TextCommandType.MOVE, List.of("north"), command.getCommandText()));
    var batches = mock(CanonicalMovementBatchRepository.class);
    var deadline = mock(OperationDeadline.class);
    var budget = mock(CanonicalGameplayOriginalNewCapacityExecutionBudget.class);
    when(installation.movementDeadline()).thenReturn(deadline);
    when(installation.withMovementBudget(eq(deadline), any()))
        .thenAnswer(call ->
            call.<Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, ?>>getArgument(1)
                .apply(budget));
    when(admissions.readMovementBinding(TRANSITION, NAMESPACE, SESSION_DIGEST, budget))
        .thenThrow(new IllegalStateException("Controlled admission deadline"));

    assertThatThrownBy(
            () -> receiver.executeOrdinaryDurable(command, parser, installation, batches))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Controlled admission deadline");
    var ordered = inOrder(installation, admissions);
    ordered.verify(installation).movementDeadline();
    ordered.verify(installation).withMovementBudget(eq(deadline), any());
    ordered.verify(admissions).readMovementBinding(TRANSITION, NAMESPACE, SESSION_DIGEST, budget);
    verifyNoInteractions(executor, planner, world, batches);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ordinaryWorldCallbackRefusesLeaseLostDuringItsExactRootRead(boolean expiredReply) {
    var command = durableCommand();
    command.setId(9L);
    command.setSourceType("PLAYER");
    var parser = mock(TextCommandParser.class);
    when(parser.parse(command.getCommandText()))
        .thenReturn(
            new TextCommand(TextCommandType.MOVE, List.of("north"), command.getCommandText()));
    var batches = mock(CanonicalMovementBatchRepository.class);
    var budget = mock(CanonicalGameplayOriginalNewCapacityExecutionBudget.class);
    var deadline = mock(OperationDeadline.class);
    when(installation.movementDeadline()).thenReturn(deadline);
    when(batches.forBudget(budget)).thenReturn(batches);
    when(admissions.readMovementBinding(TRANSITION, NAMESPACE, SESSION_DIGEST, budget))
        .thenReturn(binding);
    when(installation.withMovementBudget(eq(deadline), any()))
        .thenAnswer(call ->
            call.<Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, ?>>getArgument(1)
                .apply(budget));

    var plan = plan(3);
    var effect = UUID.fromString("12345678-1234-7123-8123-123456789abc");
    var move = new RetainedMove(plan, new Root(effect, plan.digest(), false));
    var owner =
        new Owner(
            TENANT,
            INSTANCE,
            REGION,
            1L,
            3L,
            "b".repeat(64),
            "game-session-service",
            "current-owner");
    var reference = new CommandRef(9L, TRANSITION, SESSION_DIGEST);
    var batch =
        new Batch(
            UUID.randomUUID(),
            0L,
            3L,
            owner.leaseTokenCorrelation(),
            effect,
            plan.digest(),
            reference,
            State.STAGED,
            false);
    var leaseLost = new AtomicBoolean();
    var grantDeadline = mock(OperationDeadline.class);
    var grantClock = Clock.systemUTC();
    when(grantDeadline.isExpiredIncludingWallCutoff(grantClock))
        .thenAnswer(call -> expiredReply && leaseLost.get());
    var live =
        new Ledger(
            owner,
            new Snapshot(owner, -1L, null, batch, null),
            PendingObservation.STAGED,
            grantDeadline,
            grantClock);
    var observedRootReads = new AtomicInteger();
    when(installation.observeMovementLedger(batches, Phase.READ, deadline))
        .thenAnswer(call -> {
          if (leaseLost.get() && !expiredReply) {
            throw new IllegalStateException("Controlled actual lease lost");
          }
          return live;
        });
    when(batches.readRoot(owner, CommandActor.of(plan)))
        .thenAnswer(call -> {
          // The first dispatch gate remains valid. The callback's SQL read returns the exact
          // original root, but the private lease disappears while this read is in progress.
          if (observedRootReads.incrementAndGet() == 2) leaseLost.set(true);
          return Optional.of(move);
        });
    when(executor.executeOrdinaryAdmitted(
            eq(binding),
            eq(installation),
            eq("command-1"),
            eq("north"),
            eq(NAMESPACE),
            eq(planner),
            eq(world),
            eq(batches),
            eq(reference),
            eq(command.getCommandText()),
            eq(deadline),
            any()))
        .thenAnswer(call ->
            call.<BiFunction<Batch, RetainedMove, WorldReceipt>>getArgument(11).apply(batch, move));
    when(world.commit(move, deadline))
        .thenAnswer(call -> {
          // This is the World callback, before any actual World mutation.
          receiver.requireOrdinaryDispatch(move);
          return new WorldReceipt(
              effect, plan.digest(), plan.toRoomId(), plan.fromLocationVersion() + 1L);
        });

    assertThatThrownBy(
            () -> receiver.executeOrdinaryDurable(command, parser, installation, batches))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            expiredReply
                ? "Exact canonical movement ledger unavailable"
                : "Controlled actual lease lost");
    assertThat(observedRootReads.get()).isEqualTo(2);
    assertThatThrownBy(() -> receiver.requireOrdinaryDispatch(move))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("dispatch is unavailable");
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
