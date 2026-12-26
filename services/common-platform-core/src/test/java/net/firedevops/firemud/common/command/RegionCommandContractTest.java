package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.Empty;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.command.BatchTransitions.Apply;
import net.firedevops.firemud.common.command.BatchTransitions.Finish;
import net.firedevops.firemud.common.command.BatchTransitions.Progress;
import net.firedevops.firemud.common.command.BatchTransitions.Seal;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.BatchTransitions.Settle;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandIntake.Binding;
import net.firedevops.firemud.common.command.CommandIntake.Locked;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.LookDecision;
import net.firedevops.firemud.common.command.CommandTransitions.Queued;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.CommandTransitions.Step;
import net.firedevops.firemud.gamesession.v1.LookProof;
import org.junit.jupiter.api.Test;

class RegionCommandContractTest {
  @Test
  void everyEdgeIsExplicitAndTerminalOutcomesAreFinal() {
    var edges =
        Map.of(
            State.WAITING, List.of(State.IN_BATCH, State.LOST_BEFORE_STAGING, State.NOT_APPLIED),
            State.IN_BATCH, List.of(State.APPLIED, State.REFUSED, State.NEVER));
    for (var from : State.values()) {
      for (var to : State.values()) {
        assertEquals(
            edges.getOrDefault(from, List.of()).contains(to), from.permits(to), from + " -> " + to);
      }
    }
  }

  @Test
  void cancellationDoesNotPromoteTheNextCommandIntoTheOldPlan() {
    var c = CANCELLED;
    assertEquals(
        Seal.RECHECK_ELIGIBILITY,
        BatchTransitions.seal(c.pick(), c.plan(), TURN, false, c.waiting(), Optional.empty()));
    for (var replacement : List.of(ROUTE, c.nextPlan())) {
      assertEquals(
          Seal.REJECT,
          BatchTransitions.seal(
              c.pick(),
              c.plan(),
              TURN,
              false,
              c.waiting(),
              Optional.of(
                  new Sealed(SEALED.id(), TURN, List.of(replacement), Optional.of(BATCH)))));
    }
    var remaining =
        SUBSET.toBuilder().setMembers(0, SUBSET.getMembers(0).toBuilder().setOrdinal(0)).build();
    remaining = remaining.toBuilder().setDigest(MoveBatchContract.digest(remaining)).build();
    var partialSeal =
        new Sealed(remaining.getBatchId(), TURN, PARTIAL.sealed(), Optional.of(remaining));
    assertEquals(
        Seal.SEAL,
        BatchTransitions.seal(
            PARTIAL.pick(),
            PARTIAL.plan(),
            TURN,
            false,
            PARTIAL.waiting(),
            Optional.of(partialSeal)));
    assertEquals(TURN.getTickId() + 1, PARTIAL.nextTick());
    assertEquals(TURN.getTickId(), c.nextTick());
    var next = TURN.toBuilder().setTickId(c.nextTick()).build();
    assertEquals(
        Seal.SEAL,
        BatchTransitions.seal(
            c.pick().toBuilder().setTurn(next).setMoves(0, EAST).build(),
            c.plan().toBuilder().setTurn(next).setPlans(0, c.nextPlan()).build(),
            next,
            false,
            c.waiting(),
            Optional.of(new Sealed(SEALED.id(), next, List.of(c.nextPlan()), Optional.empty()))));
  }

  @Test
  void sealRequiresTheSameOwnerTickRevisionAndNoOpenBatch() {
    var c = CANCELLED;
    var waiting = Map.of(NORTH.getCommandId(), NORTH);
    assertEquals(
        Seal.SEAL,
        BatchTransitions.seal(c.pick(), c.plan(), TURN, false, waiting, Optional.of(SEALED)));
    assertEquals(
        Seal.REJECT,
        BatchTransitions.seal(c.pick(), c.plan(), TURN, true, waiting, Optional.of(SEALED)));
    assertEquals(
        Seal.REJECT,
        BatchTransitions.seal(
            c.pick(),
            c.plan(),
            TURN,
            false,
            Map.of(NORTH.getCommandId(), NORTH.toBuilder().setCommandRevision(2).build()),
            Optional.of(SEALED)));
    for (var current :
        List.of(TURN.toBuilder().setOwner(EIGHT).build(), TURN.toBuilder().setTickId(11).build())) {
      assertEquals(
          Seal.REJECT,
          BatchTransitions.seal(c.pick(), c.plan(), current, false, waiting, Optional.of(SEALED)));
    }
  }

  @Test
  void admissionUnderTheSessionLockConsumesTheLastPlaceExactlyOnce() {
    int free = ONE_PLACE.free();
    long settled = 0;
    for (var command : ONE_PLACE.arrivals()) {
      var row = new Locked(SEVEN, Optional.of("1"), 1, settled++, true, free, 0);
      if (CommandIntake.admission(WINDOW, command, true, Optional.empty(), row)
          == Admission.ACCEPT) {
        free--;
      }
    }
    assertEquals(ONE_PLACE.accepted(), ONE_PLACE.free() - free);
    var original = Binding.of(FIRST);
    assertEquals(
        Admission.RETURN_EXISTING,
        CommandIntake.admission(WINDOW, FIRST, true, Optional.of(original), TRANSFERRED));
    for (var collision :
        List.of(
            new Binding("other", original.actor(), original.fingerprint()),
            new Binding(original.subject(), "other", original.fingerprint()),
            new Binding(original.subject(), original.actor(), "other"))) {
      assertEquals(
          Admission.REFUSE,
          CommandIntake.admission(WINDOW, FIRST, true, Optional.of(collision), OPEN));
    }
  }

  private static final Progress OPEN_SEVEN =
      new Progress(SEVEN, 9, Optional.of(BATCH.getBatchId()));
  private static final Progress OPEN_NINE = new Progress(NINE, 9, Optional.of(BATCH.getBatchId()));
  private static final Sealed SEALED =
      new Sealed(BATCH.getBatchId(), TURN, List.of(ROUTE), Optional.of(BATCH));

  @Test
  void lateApplyAndSettleAgreeInBothOrdersAndAcrossLostReplies() {
    assertEquals(BATCH.getDigest(), MoveBatchContract.digest(BATCH));
    assertEquals(
        Apply.NOT_OWNER, BatchTransitions.apply(Optional.empty(), 9, BATCH, Optional.empty()));
    assertEquals(
        Settle.INSTALL_EMPTY, BatchTransitions.settle(Optional.empty(), INSTALL, Optional.empty()));
    for (var race : LATE_SEND) {
      var stored = Optional.of(race.lasting());
      if (race.applyFirst()) {
        assertEquals(
            Apply.CHECK_AND_APPLY,
            BatchTransitions.apply(Optional.of(SEVEN), 9, BATCH, Optional.empty()));
        assertEquals(
            Settle.KEEP_ANSWERS, BatchTransitions.settle(Optional.of(INSTALL), TAKEOVER, stored));
        assertEquals(6, race.lasting().getAnswers(0).getAppliedVersion());
      } else {
        assertEquals(
            Settle.RECORD_NEVER,
            BatchTransitions.settle(Optional.of(INSTALL), TAKEOVER, Optional.empty()));
        assertTrue(race.lasting().getAnswers(0).hasNever());
      }
      assertEquals(
          Apply.RETURN_STORED, BatchTransitions.apply(Optional.of(NINE), 9, BATCH, stored));
      assertEquals(Settle.REPLAY, BatchTransitions.settle(Optional.of(TAKEOVER), TAKEOVER, stored));
      assertEquals(Finish.COMMIT, BatchTransitions.finish(OPEN_NINE, NINE, SEALED, false, stored));
      assertEquals(Finish.REJECT, BatchTransitions.finish(OPEN_NINE, SEVEN, SEALED, false, stored));
    }
    assertEquals(
        Apply.NOT_OWNER, BatchTransitions.apply(Optional.of(NINE), 9, BATCH, Optional.empty()));
    assertEquals(
        Finish.REJECT, BatchTransitions.finish(OPEN_SEVEN, SEVEN, SEALED, false, Optional.empty()));
  }

  @Test
  void ownerCountOutlivesTheEpochAndWorldMaySkipADeadOwner() {
    assertTrue(CommandTransitions.installsSuccessor(SEVEN, EIGHT));
    assertFalse(CommandTransitions.installsSuccessor(SEVEN, NINE));
    assertTrue(
        CommandTransitions.installsSuccessor(SEVEN, EIGHT.toBuilder().setRegionEpoch(2).build()));
    assertFalse(
        CommandTransitions.installsSuccessor(
            SEVEN, EIGHT.toBuilder().setRegionEpoch(2).setOwnerCount(1).build()));
    assertEquals(
        Settle.STALE, BatchTransitions.settle(Optional.of(TAKEOVER), LATE_EIGHT, Optional.empty()));
    assertEquals(
        Settle.CONFLICT,
        BatchTransitions.settle(
            Optional.of(TAKEOVER),
            TAKEOVER.toBuilder().setNothingForWorld(Empty.getDefaultInstance()).build(),
            Optional.empty()));
    assertEquals(
        Settle.CONFLICT,
        BatchTransitions.settle(
            Optional.of(TAKEOVER),
            TAKEOVER.toBuilder().setInstalling(NINE.toBuilder().setExecutorFence("other")).build(),
            Optional.empty()));
  }

  @Test
  void alteredBatchOrIncompleteEvidenceCannotFinish() {
    var member = BATCH.getMembers(0);
    var changed =
        BATCH.toBuilder()
            .setMembers(
                0, member.toBuilder().setRoute(member.getRoute().toBuilder().setExitId(999)))
            .build();
    var stored = LATE_SEND.getFirst().lasting();
    for (var bad :
        List.of(
            changed,
            BATCH.toBuilder().clearMembers().build(),
            BATCH.toBuilder().addMembers(member).build(),
            BATCH.toBuilder().clearDigest().build())) {
      assertEquals(
          Apply.CONFLICT, BatchTransitions.apply(Optional.of(SEVEN), 9, bad, Optional.of(stored)));
    }
    var rebound = changed.toBuilder().setDigest(MoveBatchContract.digest(changed)).build();
    assertTrue(MoveBatchContract.valid(rebound));
    assertEquals(
        Apply.CONFLICT,
        BatchTransitions.apply(Optional.of(SEVEN), 9, rebound, Optional.of(stored)));
    var answer = stored.getAnswers(0);
    for (var invalid :
        List.of(
            stored.toBuilder().clearAnswers().build(),
            stored.toBuilder().addAnswers(answer).build(),
            stored.toBuilder().setAnswers(0, answer.toBuilder().setAppliedVersion(7)).build(),
            stored.toBuilder().setAnswers(0, answer.toBuilder().clearOrdinal()).build(),
            stored.toBuilder().setAnswers(0, answer.toBuilder().setRefusedReason("")).build())) {
      assertFalse(MoveBatchContract.answersMatch(BATCH, invalid));
    }
  }

  @Test
  void emptyQueuesPreservePaceButDoNotHoldLook() {
    var c = EMPTY_QUEUE;
    assertEquals(
        c.firstTick(),
        CommandTransitions.firstStepTick(
            c.nextTick(), Optional.of(c.lastStep()), c.delayMs(), c.tickMs()));
    assertEquals(c.lookWaits(), Step.WAITING.holdsLook(c.firstTick(), c.lookTick() + 1));
    assertEquals(15, CommandTransitions.firstStepTick(11, Optional.of(10L), 1001, 250));
    assertEquals(20, CommandTransitions.firstStepTick(11, Optional.of(10L), 1000, 100));
    assertEquals(11, CommandTransitions.firstStepTick(11, Optional.empty(), 1000, 250));
    assertTrue(Step.UNSAVED.holdsLook(14, 13));
    assertTrue(Step.SEALED.holdsLook(14, 13));
    assertTrue(Step.WAITING.holdsLook(14, 14));
    assertFalse(Step.FINISHED.holdsLook(14, 14));
  }

  @Test
  void aWallDropsOnlyTheWaitingPlaceDependentSuffixAtFinish() {
    var c = FAILED_EAST;
    assertEquals("WALL", c.failedStep().getRefusalReason());
    assertEquals(
        c.dropped(),
        c.waiting().entrySet().stream()
            .filter(e -> e.getValue().droppedByFailure(c.brokenPath()))
            .map(Map.Entry::getKey)
            .toList());
    assertFalse(new Queued(State.WAITING, 5, true).droppedByFailure(c.brokenPath()));
    assertFalse(new Queued(State.IN_BATCH, 1, true).droppedByFailure(c.brokenPath()));
    assertTrue(new Queued(State.WAITING, 1, true).droppedByStepBack(2, Admission.ACCEPT));
    assertFalse(new Queued(State.IN_BATCH, 1, true).droppedByStepBack(2, Admission.ACCEPT));
    assertFalse(new Queued(State.WAITING, 3, true).droppedByStepBack(2, Admission.ACCEPT));
  }

  @Test
  void bothParticipantsProveNineEvenWhenTheirWorkTicksDiffer() {
    var floor = LOOK.getFloor();
    assertEquals(9, floor.getCommittedTick());
    for (var span : List.of(LOOK.getWorld(), LOOK.getEntity())) {
      var proof =
          LookProof.newBuilder()
              .setFloor(floor)
              .setAppliedWorkTick(span.getLastWorkTick())
              .setServedThroughTick(9)
              .setComponentVersion("component-" + span.getLastWorkTick())
              .build();
      assertTrue(CommandTransitions.provesFloor(floor, span, proof));
      assertFalse(
          CommandTransitions.provesFloor(
              floor, span, proof.toBuilder().setServedThroughTick(8).build()));
      assertFalse(
          CommandTransitions.provesFloor(
              floor,
              span,
              proof.toBuilder().setAppliedWorkTick(span.getLastWorkTick() - 1).build()));
      assertFalse(
          CommandTransitions.provesFloor(
              floor,
              span,
              proof.toBuilder().setFloor(floor.toBuilder().setRoomInstanceId(102)).build()));
      assertFalse(
          CommandTransitions.provesFloor(
              floor, span.toBuilder().clearNoLaterWorkThroughTick().build(), proof));
    }
  }

  @Test
  void ownerLossAloneCannotCancelCommands() {
    for (var c : LOST_OWNER) {
      assertEquals(
          c.expected(),
          CommandTransitions.waitingAfterHandoff(
              HOLDER_A, Optional.of(HOLDER_A), c.holder(), false));
      assertEquals(c.command() == State.LOST_BEFORE_STAGING, c.expected() == Disposition.LOST);
    }
    assertEquals(
        Disposition.ASK_HOLDER,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NOT_SERVED, false));
    assertEquals(
        Disposition.WAIT,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NO_REPLY, false));
    assertEquals(
        Disposition.DROP,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NO_REPLY, true));
  }

  @Test
  void allRefusedIsFinishedLocally() {
    var c = ALL_REFUSED;
    assertEquals(0, c.worldCalls());
    var local = new Sealed(BATCH.getBatchId(), TURN, c.sealed(), Optional.empty());
    assertEquals(
        Finish.COMMIT, BatchTransitions.finish(OPEN_SEVEN, SEVEN, local, false, Optional.empty()));
    assertEquals(List.of(State.REFUSED), c.results());
    assertEquals(
        Finish.REJECT,
        BatchTransitions.finish(
            OPEN_SEVEN,
            SEVEN,
            new Sealed(BATCH.getBatchId(), TURN, List.of(ROUTE), Optional.empty()),
            false,
            Optional.empty()));
  }

  @Test
  void idleRequiresAFreshNegativeDueWorkCheck() {
    assertTrue(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 10, true, true, false, false));
    assertFalse(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 10, true, true, false, true));
    assertFalse(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 10, true, true, true, false));
    assertFalse(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 11, true, true, false, false));
    assertFalse(CommandTransitions.canAdvanceIdle(EIGHT, SEVEN, 9, 10, true, true, false, false));
  }

  @Test
  void skippedOrUncertainGroupKeepsItsPlace() {
    for (var previous : BLOCKING_GROUPS) {
      assertFalse(previous.permitsNext());
    }
    assertTrue(CommandIntake.PreviousGroup.SETTLED.permitsNext());
    assertEquals(
        Admission.REFUSE, CommandIntake.admission(WINDOW, SECOND, true, Optional.empty(), OPEN));
  }

  @Test
  void staleOwnerRequiresReroutingTheSameIdentity() {
    var row = new Locked(NINE, Optional.of("1"), 1, 0, true, 1, 0);
    assertEquals(
        Admission.NOT_OWNER, CommandIntake.admission(WINDOW, FIRST, true, Optional.empty(), row));
    assertEquals(FIRST.getCommandId(), REROUTED.getCommandId());
    assertEquals(
        Admission.ACCEPT, CommandIntake.admission(WINDOW, REROUTED, true, Optional.empty(), row));
  }

  @Test
  void dueHitBehindPacedStepDoesNotBlockTheClock() {
    for (var work : AT_TWELVE) {
      assertEquals(work.eligible(), CommandTransitions.eligible(work.head(), work.firstTick(), 12));
    }
    boolean eligible =
        AT_TWELVE.stream()
            .anyMatch(work -> CommandTransitions.eligible(work.head(), work.firstTick(), 12));
    assertTrue(
        CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 11, 12, true, true, false, eligible));
    assertTrue(CommandTransitions.eligible(true, 14, 14));
  }

  @Test
  void takeoverUsesTheExactWorldSubsetAndRetainsLocalRefusals() {
    var request = TAKEOVER.toBuilder().setOpenBatch(SUBSET).build();
    var progress = new Progress(NINE, 9, Optional.of(MIXED.id()));
    for (var race : MIXED_SEND) {
      var stored = Optional.of(race.lasting());
      assertEquals(
          race.applyFirst() ? Settle.KEEP_ANSWERS : Settle.RECORD_NEVER,
          BatchTransitions.settle(
              Optional.of(INSTALL), request, race.applyFirst() ? stored : Optional.empty()));
      assertEquals(SUBSET.getDigest(), race.lasting().getDigest());
      assertEquals(1, race.lasting().getAnswers(0).getOrdinal());
      assertEquals("WALL", MIXED.plans().getFirst().getRefusalReason());
      assertEquals(Finish.COMMIT, BatchTransitions.finish(progress, NINE, MIXED, false, stored));
      assertEquals(
          Finish.REJECT,
          BatchTransitions.finish(
              progress, NINE, MIXED, false, Optional.of(LATE_SEND.getFirst().lasting())));
    }
  }

  @Test
  void repeatedFinishDoesNotTouchTheNextCommandOrAnotherBatch() {
    assertEquals(
        REPEATED.expected(),
        BatchTransitions.finish(REPEATED.progress(), NINE, SEALED, true, Optional.empty()));
    assertNotEquals(REPEATED.waiting().getCommandId(), NORTH.getCommandId());
    var stored = Optional.of(LATE_SEND.getFirst().lasting());
    for (var progress :
        List.of(
            new Progress(NINE, 8, Optional.of(SEALED.id())),
            new Progress(NINE, 9, Optional.of(MIXED.id())),
            REPEATED.progress())) {
      assertEquals(Finish.REJECT, BatchTransitions.finish(progress, NINE, SEALED, false, stored));
    }
  }

  @Test
  void brokenPathAlsoRefusesUnsavedSteps() {
    var broken = new Locked(SEVEN, Optional.of("1"), 1, 1, true, 1, 1);
    assertEquals(
        Admission.EARLIER_STEP_FAILED,
        CommandIntake.admission(WINDOW, SECOND, true, Optional.empty(), broken));
    var after = new Locked(SEVEN, Optional.of("1"), 1, 2, true, 1, 1);
    assertEquals(
        Admission.ACCEPT,
        CommandIntake.admission(WINDOW, AFTER_NOTICE, true, Optional.empty(), after));
    assertEquals(2, CommandTransitions.resumedPath(1, 1));
    assertEquals(2, CommandTransitions.resumedPath(2, 1));
    assertFalse(new Queued(State.WAITING, 2, true).droppedByFailure(1));
  }

  @Test
  void transferKeepsSavedInputButRejectsTheOldGeneration() {
    assertEquals(
        Disposition.KEEP,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.REPLACED, false));
    assertEquals(
        Admission.STALE_BINDING,
        CommandIntake.admission(WINDOW, SECOND, true, Optional.empty(), TRANSFERRED));
    assertEquals(
        Admission.STALE_BINDING,
        CommandIntake.admission(
            WINDOW,
            FIRST,
            true,
            Optional.empty(),
            new Locked(SEVEN, Optional.empty(), 1, 0, true, 1, 0)));
    assertFalse(Admission.STALE_BINDING.breaksPath(true));
    assertFalse(CommandTransitions.lostWithServer(State.WAITING, 1, 1, true));
    assertFalse(CommandTransitions.lostWithServer(State.WAITING, 2, 1, false));
    assertFalse(CommandTransitions.lostWithServer(State.IN_BATCH, 1, 1, false));
    assertTrue(CommandTransitions.lostWithServer(State.WAITING, 1, 1, false));
  }

  @Test
  void deletedIdsAndBatchesStayRetired() {
    assertTrue(AFTER_CLEANUP.pastCutoff(FIRST.getCommandId()));
    assertEquals(
        Admission.REFUSE,
        CommandIntake.admission(AFTER_CLEANUP, FIRST, true, Optional.empty(), OPEN));
    assertEquals(
        Admission.REFUSE,
        CommandIntake.admission(AFTER_CLEANUP, FIRST, true, Optional.of(Binding.of(FIRST)), OPEN));
    assertFalse(WINDOW.accepts("not-timestamped"));
    assertFalse(
        new CommandIntake.IdWindow(
                CREATED.minusSeconds(2), WINDOW.refuseBefore(), WINDOW.futureAllowance())
            .accepts(FIRST.getCommandId()));
    assertTrue(
        new CommandIntake.IdWindow(
                CREATED.plus(java.time.Duration.ofHours(24)), CREATED, WINDOW.futureAllowance())
            .accepts(FIRST.getCommandId()));
    assertEquals(
        Apply.STALE_TICK,
        BatchTransitions.apply(Optional.of(SEVEN), LATER_WORLD_TICK, BATCH, Optional.empty()));
    assertEquals(
        Apply.RETURN_STORED,
        BatchTransitions.apply(
            Optional.of(SEVEN),
            LATER_WORLD_TICK,
            BATCH,
            Optional.of(LATE_SEND.getFirst().lasting())));
  }

  @Test
  void lookRechecksTheBarrierAndNeverAnswersWithTheOldRoomOnTimeout() {
    for (var stage : NORTH_EAST_LOOK) {
      assertEquals(
          stage.expected(), CommandTransitions.look(stage.steps(), stage.nextTick(), false));
      if (stage.expected() == LookDecision.WAIT) {
        assertEquals(
            LookDecision.STEP_UNDER_WAY,
            CommandTransitions.look(stage.steps(), stage.nextTick(), true));
      } else {
        assertEquals(ROUTE.getRoute().getToRoomInstanceId(), stage.room());
      }
    }
  }

  @Test
  void sealRejectsADifferentWorldSubsetEvenWithAValidDigest() {
    var c = CANCELLED;
    var waiting = Map.of(NORTH.getCommandId(), NORTH);
    for (var world : List.of(SUBSET, BATCH)) {
      var wrong =
          new Sealed(
              world.getBatchId(),
              TURN,
              List.of(ROUTE),
              world.equals(BATCH) ? Optional.empty() : Optional.of(world));
      assertEquals(
          Seal.REJECT,
          BatchTransitions.seal(c.pick(), c.plan(), TURN, false, waiting, Optional.of(wrong)));
    }
    var pick = c.pick().toBuilder().addMoves(OTHER).build();
    var plan = c.plan().toBuilder().setPlans(0, LOCAL).addPlans(OTHER_ROUTE).build();
    var both = Map.of(NORTH.getCommandId(), NORTH, OTHER.getCommandId(), OTHER);
    assertEquals(
        Seal.SEAL, BatchTransitions.seal(pick, plan, TURN, false, both, Optional.of(MIXED)));
    assertEquals(
        Seal.REJECT,
        BatchTransitions.seal(
            pick,
            plan,
            TURN,
            false,
            both,
            Optional.of(new Sealed(MIXED.id(), TURN, List.of(OTHER_ROUTE, LOCAL), MIXED.world()))));
  }

  @Test
  void sameOwnerReplayRequiresRetainedSettlementAnswers() {
    assertEquals(
        Settle.CONFLICT,
        BatchTransitions.settle(Optional.of(TAKEOVER), TAKEOVER, Optional.empty()));
    assertEquals(
        Settle.REPLAY, BatchTransitions.settle(Optional.of(INSTALL), INSTALL, Optional.empty()));
  }

  @Test
  void lateAndRepeatedPathNoticesAreIdempotent() {
    var c = LATE_NOTICE;
    long resumed = CommandTransitions.resumedPath(c.currentPath(), c.north().getBrokenPath());
    assertEquals(2, resumed);
    assertEquals(2, CommandTransitions.resumedPath(resumed, c.north().getBrokenPath()));
    assertFalse(c.south().droppedByFailure(c.north().getBrokenPath()));
    assertTrue(c.south().droppedByFailure(c.east().getBrokenPath()));
    assertTrue(Admission.REFUSE.breaksPath(true));
    assertFalse(Admission.NOT_OWNER.breaksPath(true));
    assertFalse(Admission.REFUSE.breaksPath(false));
    assertFalse(new Queued(State.WAITING, 1, true).droppedByStepBack(2, Admission.REFUSE));
  }

  @Test
  void goneIsOnlyDecisiveForTheHolderStillGoverningUnderLock() {
    for (var reply : GONE) {
      assertEquals(
          reply.expected(),
          CommandTransitions.waitingAfterHandoff(
              reply.asked(), reply.current(), HolderEvidence.GONE, false));
    }
  }

  @Test
  void theFinalAgeCheckUsesTheCommittedCutoffEvenAfterClockRollback() {
    assertTrue(WINDOW.accepts(FIRST.getCommandId()));
    assertFalse(RESUMED_SAVE.accepts(FIRST.getCommandId()));
    assertEquals(
        AFTER_CLEANUP.refuseBefore(), RESUMED_SAVE.advancedCutoff(java.time.Duration.ofDays(2)));
    assertEquals(
        AFTER_CLEANUP.refuseBefore(), AFTER_CLEANUP.advancedCutoff(java.time.Duration.ofHours(24)));
  }

  @Test
  void laterAppliesCannotChangeTheOriginalSettleResponse() {
    var c = SETTLED_FIVE;
    var install = c.install();
    assertEquals(5, install.getOpenBatch().getTurn().getTickId());
    for (long tick : c.laterTicks()) {
      assertTrue(tick > install.getOpenBatch().getTurn().getTickId());
      assertEquals(
          Settle.REPLAY,
          BatchTransitions.settle(Optional.of(install), install, Optional.of(c.answers())));
      assertEquals(
          Apply.RETURN_STORED,
          BatchTransitions.apply(
              Optional.of(NINE), tick, install.getOpenBatch(), Optional.of(c.answers())));
    }
  }
}
