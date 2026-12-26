package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Ledger;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Snapshot;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.Root;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Controlled owner orchestration tests; no live database, World, or player session is claimed. */
class CanonicalMovementReceiptRecoveryOwnerTest {
  @ParameterizedTest
  @ValueSource(longs = {7L, 8L})
  void exactRetainedReceiptSettlesWithoutAnyOriginalLiveAdmission(long fence) {
    // The original admission is intentionally only a retained locator, not an active session
    // or an admission reader. This models the expired/retired original after dispatch.
    var fixture = new Fixture(fence, State.STAGED);
    when(fixture.world.settle(fixture.move, fixture.deadline))
        .thenReturn(Optional.of(fixture.receipt));
    fixture.commitAndClean();
    assertThat(fixture.recover()).contains(fixture.receipt);
    var order = inOrder(fixture.batches, fixture.world, fixture.installation);
    order.verify(fixture.batches).readRecoveryRoot(fixture.owner, fixture.active);
    order.verify(fixture.world).settle(fixture.move, fixture.deadline);
    order
        .verify(fixture.batches)
        .commit(fixture.owner, fixture.active, fixture.plan, fixture.receipt);
    order
        .verify(fixture.installation)
        .observeMovementLedger(fixture.batches, Phase.CLEANUP, fixture.committed, fixture.deadline);
    order.verify(fixture.batches).markCleared(fixture.owner, fixture.committed);
    fixture.requireNoDispatchOrStage();
  }

  @Test
  void aMoveThatWorldExcludedIsAbandonedWithTheMarkerItsCleanupNeeds() {
    var prepared = new Fixture(8, State.PREPARED);
    when(prepared.world.settle(prepared.move, prepared.deadline)).thenReturn(Optional.empty());
    doReturn(prepared.ledger(prepared.active, PendingObservation.STAGED))
        .when(prepared.installation)
        .observeMovementLedger(prepared.batches, Phase.STAGE, prepared.active, prepared.deadline);
    when(prepared.batches.abandon(prepared.owner, prepared.active, prepared.plan))
        .thenReturn(prepared.committed);
    prepared.cleans();
    assertThat(prepared.recover()).isEmpty();
    var order = inOrder(prepared.batches, prepared.world, prepared.installation);
    order
        .verify(prepared.installation)
        .observeMovementLedger(prepared.batches, Phase.STAGE, prepared.active, prepared.deadline);
    order.verify(prepared.world).settle(prepared.move, prepared.deadline);
    order.verify(prepared.batches).abandon(prepared.owner, prepared.active, prepared.plan);
    order.verify(prepared.batches).markCleared(prepared.owner, prepared.committed);
    assertThat(prepared.ended).containsExactly(prepared.batchId);
    verify(prepared.batches, never()).commit(any(), any(), any(), any());
    prepared.requireNoDispatchOrStage();

    // A move that was committed as applied cannot be excluded afterwards.
    var applied = new Fixture(8, State.COMMITTED);
    when(applied.world.settle(applied.move, applied.deadline)).thenReturn(Optional.empty());
    assertThatThrownBy(applied::recover).isInstanceOf(IllegalStateException.class);
    applied.requireNoMutation();
  }

  @Test
  void absentBatchNeverAsksWorldOrAltersCustody() {
    var absent = new Fixture(8, State.STAGED);
    doReturn(
            new Ledger(
                absent.owner,
                new Snapshot(absent.owner, -1, null, null, null),
                PendingObservation.ABSENT,
                absent.grantDeadline,
                Clock.systemUTC()))
        .when(absent.installation)
        .observeMovementLedger(absent.batches, Phase.READ, absent.deadline);
    assertThatThrownBy(absent::recover).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(absent.world);
    absent.requireNoMutation();
  }

  @Test
  void missingExactRetainedCommandOrWorldAnswerLeavesBatchHeld() {
    var noCommand = new Fixture(8, State.STAGED);
    when(noCommand.batches.readRecoveryRoot(noCommand.owner, noCommand.active))
        .thenThrow(new IllegalStateException("controlled missing retained command"));
    assertThatThrownBy(noCommand::recover).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(noCommand.world);
    noCommand.requireNoMutation();
    var noAnswer = new Fixture(8, State.STAGED);
    when(noAnswer.world.settle(noAnswer.move, noAnswer.deadline))
        .thenThrow(new IllegalStateException("controlled World outage"));
    assertThatThrownBy(noAnswer::recover).isInstanceOf(IllegalStateException.class);
    noAnswer.requireNoMutation();
  }

  @Test
  void mismatchedWorldReceiptCannotCompleteEvenWithExactRetainedRoot() {
    var fixture = new Fixture(8, State.STAGED);
    for (WorldReceipt wrong :
        java.util.List.of(
            new WorldReceipt(UUID.randomUUID(), fixture.plan.digest(), 11, 2),
            new WorldReceipt(fixture.effectId, "sha256:" + "a".repeat(64), 11, 2),
            new WorldReceipt(fixture.effectId, fixture.plan.digest(), 12, 2),
            new WorldReceipt(fixture.effectId, fixture.plan.digest(), 11, 3))) {
      when(fixture.world.settle(fixture.move, fixture.deadline)).thenReturn(Optional.of(wrong));
      assertThatThrownBy(fixture::recover).isInstanceOf(IllegalStateException.class);
    }
    fixture.requireNoMutation();
  }

  /** An executor may have selected another player's move after the caller found its own. */
  @Test
  void aSelectedMoveIsNeverReplacedByTheRegionsNextOne() {
    var fixture = new Fixture(8, State.STAGED);
    assertThatThrownBy(() ->
            fixture.recovery.recoverSelected(
                UUID.randomUUID(), fixture.installation, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);
    verify(fixture.world, never()).settle(any(), any());
    fixture.requireNoMutation();
    when(fixture.world.settle(fixture.move, fixture.deadline))
        .thenReturn(Optional.of(fixture.receipt));
    fixture.commitAndClean();
    assertThat(
            fixture.recovery.recoverSelected(
                fixture.batchId, fixture.installation, fixture.deadline))
        .contains(fixture.receipt);
  }

  @Test
  void commitBeforeCleanupRecoveryDoesNotRestageOrSendAndLostCleanupStaysHeld() {
    var fixture = new Fixture(8, State.COMMITTED);
    when(fixture.world.settle(fixture.move, fixture.deadline))
        .thenReturn(Optional.of(fixture.receipt));
    when(fixture.batches.commit(fixture.owner, fixture.active, fixture.plan, fixture.receipt))
        .thenReturn(fixture.committed);
    when(fixture.installation.observeMovementLedger(
            fixture.batches, Phase.CLEANUP, fixture.committed, fixture.deadline))
        .thenThrow(new IllegalStateException("controlled cleanup outage"));
    assertThatThrownBy(fixture::recover).isInstanceOf(IllegalStateException.class);
    verify(fixture.batches).commit(fixture.owner, fixture.active, fixture.plan, fixture.receipt);
    verify(fixture.batches, never()).markCleared(any(), any());
    assertThat(fixture.ended).isEmpty();
    fixture.requireNoDispatchOrStage();
  }

  private static final class Fixture {
    private final UUID tenant = UUID.randomUUID();
    private final UUID game = UUID.randomUUID();
    private final UUID region = UUID.randomUUID();
    private final UUID batchId = UUID.randomUUID();
    private final UUID effectId = UUID.fromString("12345678-1234-7123-8123-123456789abc");
    private final String originalToken = "a".repeat(64);
    private final CommandRef command = new CommandRef(9, UUID.randomUUID(), "b".repeat(64));
    private final CanonicalMovementPlan plan =
        new CanonicalMovementPlan(
            tenant,
            game,
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            region,
            1,
            7,
            "original-move",
            10,
            1,
            11);
    private final WorldReceipt receipt = new WorldReceipt(effectId, plan.digest(), 11, 2);
    private final Owner owner;
    private final Batch active;
    private final Batch committed = batch(State.COMMITTED);
    private final RetainedMove move;
    private final Installation installation = mock();
    private final CanonicalWorldMovementClient world = mock();
    private final CanonicalMovementBatchRepository batches = mock();
    private final CanonicalGameplayOriginalNewCapacityExecutionBudget budget = mock();
    private final OperationDeadline deadline = mock();
    private final OperationDeadline grantDeadline = mock();
    private final java.util.List<UUID> ended = new java.util.ArrayList<>();
    private final CanonicalMovementReceiptRecoveryOwner recovery =
        new CanonicalMovementReceiptRecoveryOwner(batches, world, ended::add);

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
      active = batch(state);
      move = new RetainedMove(plan, new Root(effectId, plan.digest(), state == State.COMMITTED));
      when(batches.forBudget(budget)).thenReturn(batches);
      when(installation.withMovementBudget(eq(deadline), any()))
          .thenAnswer(call ->
              call.<Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, ?>>getArgument(1)
                  .apply(budget));
      when(batches.readRecoveryRoot(owner, active)).thenReturn(move);
      doReturn(
              ledger(
                  active,
                  state == State.PREPARED ? PendingObservation.ABSENT : PendingObservation.STAGED))
          .when(installation)
          .observeMovementLedger(batches, Phase.READ, deadline);
    }

    private Batch batch(State state) {
      return new Batch(
          batchId, 0, 7, originalToken, effectId, plan.digest(), command, state, false);
    }

    private Ledger ledger(Batch batch, PendingObservation pending) {
      boolean terminal = batch.state() == State.COMMITTED;
      return new Ledger(
          owner,
          new Snapshot(
              owner, terminal ? 0 : -1, terminal ? batchId : null, batch, terminal ? batch : null),
          pending,
          grantDeadline,
          Clock.systemUTC());
    }

    private void commitAndClean() {
      when(batches.commit(owner, active, plan, receipt)).thenReturn(committed);
      cleans();
    }

    private void cleans() {
      doReturn(ledger(committed, PendingObservation.APPLIED))
          .when(installation)
          .observeMovementLedger(batches, Phase.CLEANUP, committed, deadline);
    }

    private Optional<WorldReceipt> recover() {
      return recovery.recoverCurrent(installation, deadline);
    }

    private void requireNoDispatchOrStage() {
      verify(world, never()).commit(any(), any());
      verify(batches, never()).markStaged(any(), any());
      verify(batches, never()).prepare(any(), any(), any(), any(), any());
    }

    private void requireNoMutation() {
      requireNoDispatchOrStage();
      verify(batches, never()).commit(any(), any(), any(), any());
      verify(batches, never()).abandon(any(), any(), any());
      verify(batches, never()).markCleared(any(), any());
    }
  }
}
