package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Ledger;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Snapshot;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.StageResult;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.CommandActor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.Root;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Controlled orchestration receipts only, not a live region, database, or World proof. */
class CanonicalOrdinaryMovementExecutorTest {
  @Test
  void onlyActualStageTransitionPermitsNewDispatchThenCommitBeforeCleanup() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(true);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    fixture.answerSend();
    fixture.commitAndCleanup();
    assertThat(fixture.execute()).isEqualTo(fixture.receipt);
    var order = inOrder(fixture.batches, fixture.installation, fixture.world, fixture.dispatch);
    order
        .verify(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.STAGE, fixture.initial, fixture.deadline);
    order.verify(fixture.batches).markStaged(fixture.owner, fixture.initial);
    order.verify(fixture.world).readReceipt(fixture.move, fixture.deadline);
    order.verify(fixture.dispatch).apply(fixture.staged, fixture.move);
    order
        .verify(fixture.batches)
        .commit(fixture.owner, fixture.staged, fixture.plan, fixture.receipt);
    order
        .verify(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.CLEANUP, fixture.committed, fixture.deadline);
    order.verify(fixture.batches).markCleared(fixture.owner, fixture.committed);
    verifyNoInteractions(fixture.planner);
  }

  @Test
  void newRootIsPreparedDurablyBeforeAnyPhysicalStage() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(true);
    var placement = CanonicalInitialPlayerLocationRequest.getDefaultInstance();
    var route =
        CanonicalWorldMovementRoute.newBuilder()
            .setFromRoomInstanceId(10)
            .setFromLocationVersion(1)
            .setToRoomInstanceId(11)
            .build();
    when(fixture.binding.requirePlacementRequest()).thenReturn(placement);
    when(fixture.world.readRoute(placement, fixture.region, "north", fixture.deadline))
        .thenReturn(Optional.of(route));
    when(fixture.planner.planCanonicalMove(eq("dev"), any(), eq(fixture.deadline))).thenReturn(11L);
    when(fixture.batches.readRoot(fixture.owner, fixture.actor))
        .thenReturn(Optional.empty(), Optional.of(fixture.move));
    var clear =
        new Ledger(
            fixture.owner,
            new Snapshot(fixture.owner, -1, null, null, null),
            PendingObservation.ABSENT,
            fixture.grantDeadline,
            Clock.systemUTC());
    doReturn(clear, clear, fixture.ledger(fixture.staged, PendingObservation.STAGED))
        .when(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.READ, fixture.deadline);
    when(fixture.batches.prepare(
            fixture.owner, clear.snapshot(), fixture.plan, fixture.command, "MOVE north"))
        .thenReturn(fixture.initial);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    fixture.answerSend();
    fixture.commitAndCleanup();
    assertThat(fixture.execute()).isEqualTo(fixture.receipt);
    var order = inOrder(fixture.batches, fixture.installation, fixture.dispatch);
    order
        .verify(fixture.batches)
        .prepare(fixture.owner, clear.snapshot(), fixture.plan, fixture.command, "MOVE north");
    order
        .verify(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.STAGE, fixture.initial, fixture.deadline);
    order.verify(fixture.batches).markStaged(fixture.owner, fixture.initial);
    order.verify(fixture.dispatch).apply(fixture.staged, fixture.move);
  }

  @Test
  void planningCannotReserveAfterAnotherBatchCommitsAndClears() {
    var fixture = new Fixture(7, State.PREPARED);
    var placement = CanonicalInitialPlayerLocationRequest.getDefaultInstance();
    var route =
        CanonicalWorldMovementRoute.newBuilder()
            .setFromRoomInstanceId(10)
            .setFromLocationVersion(1)
            .setToRoomInstanceId(11)
            .build();
    when(fixture.binding.requirePlacementRequest()).thenReturn(placement);
    when(fixture.world.readRoute(placement, fixture.region, "north", fixture.deadline))
        .thenReturn(Optional.of(route));
    when(fixture.planner.planCanonicalMove(eq("dev"), any(), eq(fixture.deadline))).thenReturn(11L);
    when(fixture.batches.readRoot(fixture.owner, fixture.actor)).thenReturn(Optional.empty());
    var cleared =
        new Batch(
            UUID.randomUUID(),
            0,
            7,
            fixture.originalToken,
            UUID.randomUUID(),
            "d".repeat(64),
            new CommandRef(10, UUID.randomUUID(), "b".repeat(64)),
            State.COMMITTED,
            true);
    var before =
        new Ledger(
            fixture.owner,
            new Snapshot(fixture.owner, -1, null, null, null),
            PendingObservation.ABSENT,
            fixture.grantDeadline,
            Clock.systemUTC());
    var after =
        new Ledger(
            fixture.owner,
            new Snapshot(fixture.owner, 0, cleared.batchId(), null, cleared),
            PendingObservation.ABSENT,
            fixture.grantDeadline,
            Clock.systemUTC());
    doReturn(before, after)
        .when(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.READ, fixture.deadline);

    assertThatThrownBy(fixture::execute).isInstanceOf(IllegalStateException.class);
    verify(fixture.batches, never()).prepare(any(), any(), any(), any(), any());
    verify(fixture.batches, never()).markStaged(any(), any());
    verifyNoInteractions(fixture.dispatch);
  }

  @Test
  void replayedStageAckCannotAuthorizeNewSend() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(false);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    assertThatThrownBy(fixture::execute).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(fixture.dispatch, fixture.planner);
    verify(fixture.batches, never()).commit(any(), any(), any(), any());
  }

  @Test
  void failureBetweenStagingAndSendingLeavesOneSendToTheNextCall() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(true);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline))
        .thenThrow(new IllegalStateException("World is briefly unavailable"))
        .thenReturn(Optional.empty());
    fixture.answerSend();
    assertThatThrownBy(fixture::execute).hasMessage("World is briefly unavailable");
    verifyNoInteractions(fixture.dispatch);
    assertThat(fixture.executor.unsent(fixture.staged)).isTrue();

    fixture.retainStaged();
    fixture.commitAndCleanup();
    assertThat(fixture.execute()).isEqualTo(fixture.receipt);
    verify(fixture.dispatch, times(1)).apply(fixture.staged, fixture.move);
    verify(fixture.batches, times(1)).markStaged(any(), any());
    assertThat(fixture.executor.unsent(fixture.staged)).isFalse();
  }

  @Test
  void aStageCommitWhoseAnswerWasLostIsStillSentOnce() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(true);
    when(fixture.batches.markStaged(fixture.owner, fixture.initial))
        .thenThrow(new IllegalStateException("Stage answer was lost"));
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    fixture.answerSend();
    assertThatThrownBy(fixture::execute).hasMessage("Stage answer was lost");

    fixture.retainStaged();
    fixture.commitAndCleanup();
    assertThat(fixture.execute()).isEqualTo(fixture.receipt);
    verify(fixture.dispatch, times(1)).apply(fixture.staged, fixture.move);
  }

  @Test
  void aSendWhoseAnswerWasLostIsNeverRepeated() {
    var fixture = new Fixture(7, State.PREPARED);
    fixture.stage(true);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    when(fixture.dispatch.apply(fixture.staged, fixture.move))
        .thenAnswer(call -> {
          fixture.executor.claimSend(fixture.staged);
          throw new IllegalStateException("World answer was lost");
        });
    assertThatThrownBy(fixture::execute).hasMessage("World answer was lost");

    fixture.retainStaged();
    assertThatThrownBy(fixture::execute).isInstanceOf(IllegalStateException.class);
    verify(fixture.dispatch, times(1)).apply(fixture.staged, fixture.move);
    verify(fixture.batches, never()).commit(any(), any(), any(), any());
    assertThatThrownBy(() -> fixture.executor.claimSend(fixture.staged))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @ValueSource(longs = {7L, 8L})
  void retainedStagedWithoutReceiptNeverSendsOrClears(long fence) {
    var fixture = new Fixture(fence, State.STAGED);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline)).thenReturn(Optional.empty());
    assertThatThrownBy(fixture::execute).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(fixture.dispatch, fixture.planner);
    verify(fixture.batches, never()).markStaged(any(), any());
    verify(fixture.batches, never()).commit(any(), any(), any(), any());
    verify(fixture.batches, never()).markCleared(any(), any());
  }

  @Test
  void successorReadsExactOriginalReceiptAndCleansWithoutNewDispatch() {
    var fixture = new Fixture(8, State.STAGED);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline))
        .thenReturn(Optional.of(fixture.receipt));
    fixture.commitAndCleanup();
    assertThat(fixture.execute()).isEqualTo(fixture.receipt);
    verifyNoInteractions(fixture.dispatch, fixture.planner);
    verify(fixture.batches, never()).markStaged(any(), any());
    verify(fixture.batches).commit(fixture.owner, fixture.staged, fixture.plan, fixture.receipt);
    verify(fixture.batches).markCleared(fixture.owner, fixture.committed);
  }

  @Test
  void committedReceiptWithFailedCleanupLeavesDurableCustody() {
    var fixture = new Fixture(7, State.STAGED);
    when(fixture.world.readReceipt(fixture.move, fixture.deadline))
        .thenReturn(Optional.of(fixture.receipt));
    when(fixture.batches.commit(fixture.owner, fixture.staged, fixture.plan, fixture.receipt))
        .thenReturn(fixture.committed);
    when(fixture.installation.observeMovementLedger(
            fixture.batches, Phase.CLEANUP, fixture.committed, fixture.deadline))
        .thenThrow(new IllegalStateException("controlled cleanup lost"));
    assertThatThrownBy(fixture::execute).isInstanceOf(IllegalStateException.class);
    verify(fixture.batches).commit(fixture.owner, fixture.staged, fixture.plan, fixture.receipt);
    verify(fixture.batches, never()).markCleared(any(), any());
    verifyNoInteractions(fixture.dispatch, fixture.planner);
  }

  @Test
  void exactPendingDoesNotAuthorizeSuccessorOrWrongEffectCallback() {
    var successor = new Fixture(8, State.STAGED);
    var observed = successor.ledger(successor.staged, PendingObservation.STAGED);
    assertThatThrownBy(() -> observed.requireDispatch(successor.staged, successor.move))
        .isInstanceOf(IllegalStateException.class);
    var current = new Fixture(7, State.STAGED);
    var live = current.ledger(current.staged, PendingObservation.STAGED);
    live.requireDispatch(current.staged, current.move);
    assertThatThrownBy(() ->
            live.requireDispatch(
                current.staged,
                new RetainedMove(
                    current.plan, new Root(UUID.randomUUID(), current.plan.digest(), false))))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> current.ledger(current.staged, PendingObservation.ABSENT))
        .isInstanceOf(IllegalStateException.class);
  }

  private static final class Fixture {
    private final UUID tenant = UUID.randomUUID();
    private final UUID game = UUID.randomUUID();
    private final UUID region = UUID.randomUUID();
    private final UUID namespace = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID batchId = UUID.randomUUID();
    private final UUID effectId = UUID.fromString("12345678-1234-7123-8123-123456789abc");
    private final String originalToken = "a".repeat(64);
    private final CommandRef command = new CommandRef(9, UUID.randomUUID(), "b".repeat(64));
    private final CanonicalMovementPlan plan =
        new CanonicalMovementPlan(
            tenant, game, namespace, "SHARED", character, region, 1, 7, "move-1", 10, 1, 11);
    private final CommandActor actor = CommandActor.of(plan);
    private final RetainedMove move =
        new RetainedMove(plan, new Root(effectId, plan.digest(), false));
    private final WorldReceipt receipt = new WorldReceipt(effectId, plan.digest(), 11, 2);
    private final Owner owner;
    private final Batch initial;
    private final Batch staged = batch(State.STAGED);
    private final Batch committed = batch(State.COMMITTED);
    private final MovementBinding binding = mock();
    private final Installation installation = mock();
    private final CanonicalWorldMovementClient world = mock();
    private final GameLogicClient planner = mock();
    private final CanonicalMovementBatchRepository batches = mock();
    private final CanonicalGameplayOriginalNewCapacityExecutionBudget budget = mock();
    private final OperationDeadline deadline = mock();
    private final OperationDeadline grantDeadline = mock();
    private final BiFunction<Batch, RetainedMove, WorldReceipt> dispatch = mock();
    private final CanonicalMovementExecutor executor = new CanonicalMovementExecutor(mock());

    private Fixture(long fence, State state) {
      owner =
          new Owner(
              tenant,
              game,
              region,
              1,
              fence,
              fence == 7 ? originalToken : "c".repeat(64),
              "game-session-service",
              "owner");
      initial = batch(state);
      var identity = mock(CanonicalGameplayBindingIdentity.class);
      when(binding.identity()).thenReturn(identity);
      when(identity.tenantId()).thenReturn(tenant);
      when(identity.gameInstanceId()).thenReturn(game);
      when(identity.regionId()).thenReturn(region);
      when(identity.playableStateNamespaceId()).thenReturn(namespace);
      when(identity.characterId()).thenReturn(character);
      when(identity.playableStateScope()).thenReturn("SHARED");
      when(identity.regionEpoch()).thenReturn(BigInteger.ONE);
      when(batches.forBudget(budget)).thenReturn(batches);
      when(installation.withMovementBudget(eq(deadline), any()))
          .thenAnswer(call ->
              call.<Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, ?>>getArgument(1)
                  .apply(budget));
      when(batches.readRoot(owner, actor)).thenReturn(Optional.of(move));
      when(batches.readRetained(owner, plan, command)).thenReturn(initial);
      doReturn(
              ledger(
                  initial,
                  state == State.PREPARED ? PendingObservation.ABSENT : PendingObservation.STAGED))
          .when(installation)
          .observeMovementLedger(batches, Phase.READ, deadline);
    }

    private Batch batch(State state) {
      return new Batch(
          batchId, 0, 7, originalToken, effectId, plan.digest(), command, state, false);
    }

    private Ledger ledger(Batch batch, PendingObservation pending) {
      boolean committedState = batch.state() == State.COMMITTED;
      return new Ledger(
          owner,
          new Snapshot(
              owner,
              committedState ? 0 : -1,
              committedState ? batchId : null,
              batch,
              committedState ? batch : null),
          pending,
          grantDeadline,
          Clock.systemUTC());
    }

    private void stage(boolean advanced) {
      doReturn(ledger(initial, PendingObservation.STAGED))
          .when(installation)
          .observeMovementLedger(batches, Phase.STAGE, initial, deadline);
      when(batches.markStaged(owner, initial)).thenReturn(new StageResult(staged, advanced));
      doReturn(
              ledger(initial, PendingObservation.ABSENT), ledger(staged, PendingObservation.STAGED))
          .when(installation)
          .observeMovementLedger(batches, Phase.READ, deadline);
    }

    private void answerSend() {
      when(dispatch.apply(staged, move))
          .thenAnswer(call -> {
            executor.claimSend(staged);
            return receipt;
          });
    }

    /** The next call finds the batch already STAGED. */
    private void retainStaged() {
      when(batches.readRetained(owner, plan, command)).thenReturn(staged);
      doReturn(ledger(staged, PendingObservation.STAGED))
          .when(installation)
          .observeMovementLedger(batches, Phase.READ, deadline);
    }

    private void commitAndCleanup() {
      when(batches.commit(owner, staged, plan, receipt)).thenReturn(committed);
      doReturn(ledger(committed, PendingObservation.APPLIED))
          .when(installation)
          .observeMovementLedger(batches, Phase.CLEANUP, committed, deadline);
    }

    private WorldReceipt execute() {
      return executor.executeOrdinaryAdmitted(
          binding,
          installation,
          "move-1",
          "north",
          "dev",
          planner,
          world,
          batches,
          command,
          "MOVE north",
          deadline,
          dispatch);
    }
  }
}
