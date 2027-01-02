package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.Empty;
import java.time.Duration;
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
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandNoticeEntry;
import net.firedevops.firemud.gamesession.v1.LookProof;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.gamesession.v1.TickNoticePayload;
import org.junit.jupiter.api.Test;

class RegionCommandContractTest {
  @Test
  void itemManifestsKeepHolderNumbersAndTheInternalAwardVerb() {
    assertEquals(0, ItemFact.Holder.HOLDER_UNSPECIFIED.getNumber());
    assertEquals(1, ItemFact.Holder.HOLDER_CARRIED.getNumber());
    assertEquals(2, ItemFact.Holder.HOLDER_GROUND.getNumber());
    assertEquals(3, ItemFact.Holder.HOLDER_CONTAINER.getNumber());
    assertEquals(10, PlayerAction.Kind.KIND_CREATE.getNumber());
    assertEquals("CREATE", RegionalWords.commandName(PlayerAction.Kind.KIND_CREATE));
  }

  @Test
  void examinationChoosesAWholeNameAndReportsAnAmbiguousAlias() {
    var first =
        net.firedevops.firemud.entitymanagement.v1.RoomSubject.newBuilder()
            .setName("Copper dial")
            .addNames("dial")
            .build();
    var second =
        net.firedevops.firemud.entitymanagement.v1.RoomSubject.newBuilder()
            .setName("Steel dial")
            .addNames("dial")
            .build();
    assertEquals(0, InspectionNames.match("the copper dial", List.of(first, second), "").index());
    var clarification = InspectionNames.match("the dial", List.of(first, second), "");
    assertTrue(clarification.index() < 0);
    assertEquals("Which do you mean? Copper dial or Steel dial.", clarification.reply());
    var player = InspectionNames.match("Ari", List.of(first, second), "Ari");
    assertTrue(player.index() < 0);
    assertEquals("Ari is here.", player.reply());
  }

  @Test
  void itemNamesSearchBothRootsAndChooseTheOldestAccessibleMatchInEitherOrder() {
    var brass =
        ItemKind.newBuilder()
            .setKindId("2555eb2a-240b-4a14-92e3-ce58c0303516")
            .setName("a brass lamp")
            .setPlural("brass lamps")
            .addWords("lantern")
            .build();
    var tin =
        brass.toBuilder()
            .setKindId("2555eb2a-240b-4a14-92e3-ce58c0303517")
            .setName("a tin lamp")
            .setPlural("tin lamps")
            .clearWords()
            .build();
    var ground =
        ItemFact.newBuilder()
            .setItemId("019d22d0-7001-789a-8152-bb3a0aa51645")
            .setKind(brass)
            .setHolder(ItemFact.Holder.HOLDER_GROUND)
            .setQuantity(1)
            .build();
    var carried =
        ground.toBuilder()
            .setItemId("019d22d0-7002-789a-8152-bb3a0aa51645")
            .setHolder(ItemFact.Holder.HOLDER_CARRIED)
            .build();
    var other =
        carried.toBuilder().setItemId("019d22d0-7003-789a-8152-bb3a0aa51645").setKind(tin).build();
    var child =
        ground.toBuilder()
            .setItemId("019d22d0-7000-789a-8152-bb3a0aa51645")
            .setHolder(ItemFact.Holder.HOLDER_CONTAINER)
            .setContainerId("019d22d0-7004-789a-8152-bb3a0aa51645")
            .build();
    var facts = List.of(child, carried, other, ground);
    var names = new RegionalWords.ItemNames();
    java.util.function.Predicate<ItemFact> root =
        f -> f.getHolder() != ItemFact.Holder.HOLDER_CONTAINER;
    for (var order : List.of(facts, facts.reversed())) {
      assertEquals(Map.of(brass.getKindId(), ground), names.matches(order, "my LANTERN", root));
      assertEquals(
          Map.of(brass.getKindId(), carried),
          names.matches(
              order, "a BRASS lamp", f -> f.getHolder() == ItemFact.Holder.HOLDER_CARRIED));
      assertEquals(
          Map.of(brass.getKindId(), ground, tin.getKindId(), other),
          names.matches(order, "the lamps", root));
      assertTrue(names.matches(order, "an", root).isEmpty());
    }
  }

  @Test
  void everyEdgeIsExplicitAndTerminalOutcomesAreFinal() {
    var edges =
        Map.of(
            State.WAITING, List.of(State.IN_BATCH, State.NOT_APPLIED),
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
        CommandIntake.admission(WINDOW, FIRST, true, Optional.of(original), OPEN));
    for (var collision :
        List.of(
            new Binding("other", original.actor(), original.fingerprint()),
            new Binding(original.subject(), "other", original.fingerprint()),
            new Binding(original.subject(), original.actor(), EAST.getContentFingerprint()))) {
      assertEquals(
          Admission.REFUSED_ID,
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
    assertTrue(CommandTransitions.installsSuccessor(SEVEN, EIGHT, false));
    assertFalse(CommandTransitions.installsSuccessor(SEVEN, NINE, false));
    assertTrue(
        CommandTransitions.installsSuccessor(
            SEVEN, EIGHT.toBuilder().setRegionEpoch(2).build(), false));
    assertFalse(
        CommandTransitions.installsSuccessor(
            SEVEN, EIGHT.toBuilder().setRegionEpoch(2).setOwnerCount(1).build(), false));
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
  void theSecondWorldAnswerMustMatchItsOwnSealedMove() {
    var second = SUBSET.getMembers(0);
    var pair = BATCH.toBuilder().addMembers(second).build();
    var batch = pair.toBuilder().setDigest(MoveBatchContract.digest(pair)).build();
    var first = LATE_SEND.getFirst().lasting();
    var answer =
        first.getAnswers(0).toBuilder()
            .setOrdinal(second.getOrdinal())
            .setEffectId(second.getEffectId())
            .setCommandId(second.getMove().getCommandId())
            .setAppliedVersion(second.getRoute().getFromLocationVersion() + 1)
            .build();
    var answers = first.toBuilder().setDigest(batch.getDigest()).addAnswers(answer).build();
    assertTrue(MoveBatchContract.answersMatch(batch, answers));
    for (var changed :
        List.of(
            answer.toBuilder().setOrdinal(0),
            answer.toBuilder().setEffectId(first.getAnswers(0).getEffectId()),
            answer.toBuilder().setCommandId(first.getAnswers(0).getCommandId()),
            answer.toBuilder().setAppliedVersion(answer.getAppliedVersion() + 1))) {
      assertFalse(
          MoveBatchContract.answersMatch(
              batch, answers.toBuilder().setAnswers(1, changed).build()));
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
              HOLDER_A, Optional.of(HOLDER_A), c.holder(), Duration.ZERO));
      assertEquals(State.WAITING, c.command());
    }
    assertEquals(
        Disposition.KEEP,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.SERVED, Duration.ofSeconds(51)));
    assertEquals(
        Disposition.ASK_HOLDER,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NOT_SERVED, Duration.ZERO));
    assertEquals(
        Disposition.WAIT,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NO_REPLY, Duration.ofMillis(49999)));
    assertEquals(
        Disposition.KEEP,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.NO_REPLY, Duration.ofSeconds(50)));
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
    assertFalse(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 10, false, true, false, false));
    assertFalse(CommandTransitions.canAdvanceIdle(SEVEN, SEVEN, 9, 10, true, false, false, false));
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
        Admission.GAP, CommandIntake.admission(WINDOW, SECOND, true, Optional.empty(), OPEN));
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
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.REPLACED, Duration.ZERO));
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
    assertEquals(
        Disposition.KEEP,
        CommandTransitions.waitingAfterHandoff(
            HOLDER_A, Optional.of(HOLDER_A), HolderEvidence.CRASHED, Duration.ZERO));
  }

  @Test
  void deletedIdsAndBatchesStayRetired() {
    assertTrue(AFTER_CLEANUP.pastCutoff(FIRST.getCommandId()));
    assertEquals(
        Admission.REFUSED_ID,
        CommandIntake.admission(AFTER_CLEANUP, FIRST, true, Optional.empty(), OPEN));
    assertEquals(
        Admission.REFUSED_ID,
        CommandIntake.admission(AFTER_CLEANUP, FIRST, true, Optional.of(Binding.of(FIRST)), OPEN));
    assertFalse(WINDOW.accepts("not-timestamped"));
    assertFalse(
        new CommandIntake.IdWindow(
                CREATED.minusSeconds(2), WINDOW.refuseBefore(), WINDOW.futureAllowance())
            .accepts(FIRST.getCommandId()));
    assertTrue(
        new CommandIntake.IdWindow(
                CREATED.plus(java.time.Duration.ofHours(2)), CREATED, WINDOW.futureAllowance())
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
    assertEquals(2, CommandTransitions.recordBreak(2, 1));
    assertEquals(3, CommandTransitions.recordBreak(2, 3));
    assertTrue(Admission.REFUSED_ID.breaksPath(true));
    assertFalse(Admission.NOT_OWNER.breaksPath(true));
    assertFalse(Admission.REFUSED_ID.breaksPath(false));
    assertFalse(new Queued(State.WAITING, 1, true).droppedByStepBack(2, Admission.REFUSED_ID));
  }

  @Test
  void goneKeepsWorkOnlyAfterRecheckingTheGoverningHolder() {
    for (var reply : GONE) {
      assertEquals(
          reply.expected(),
          CommandTransitions.waitingAfterHandoff(
              reply.asked(), reply.current(), HolderEvidence.GONE, Duration.ZERO));
    }
  }

  @Test
  void theFinalAgeCheckUsesTheCommittedCutoffEvenAfterClockRollback() {
    assertTrue(WINDOW.accepts(FIRST.getCommandId()));
    assertFalse(RESUMED_SAVE.accepts(FIRST.getCommandId()));
    assertEquals(
        AFTER_CLEANUP.refuseBefore(), RESUMED_SAVE.advancedCutoff(java.time.Duration.ofDays(2)));
    assertEquals(
        AFTER_CLEANUP.refuseBefore(), AFTER_CLEANUP.advancedCutoff(java.time.Duration.ofHours(2)));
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

  @Test
  void onlyTheCurrentBindingAndNextSequenceCanBreakAPathOrSettleInput() {
    var full = new Locked(SEVEN, Optional.of("1"), 1, 0, true, 0, 0);
    var repeated = new Locked(SEVEN, Optional.of("1"), 1, 1, true, 0, 0);
    var otherOwner = new Locked(NINE, Optional.of("1"), 1, 0, true, 0, 0);
    var collision = Optional.of(Binding.of(SECOND));
    for (var window : List.of(WINDOW, AFTER_CLEANUP)) {
      for (var known :
          List.of(Optional.<Binding>empty(), Optional.of(Binding.of(FIRST)), collision)) {
        for (var entry :
            Map.of(
                    otherOwner, Admission.NOT_OWNER,
                    TRANSFERRED, Admission.STALE_BINDING,
                    repeated, Admission.REPEATED)
                .entrySet()) {
          var result = CommandIntake.admission(window, FIRST, true, known, entry.getKey());
          assertEquals(entry.getValue(), result);
          assertFalse(result.settlesSequence());
          assertFalse(result.breaksPath(true));
        }
      }
    }
    var changed = FIRST.toBuilder().setNormalizedRequest(SECOND.getNormalizedRequest()).build();
    assertEquals(
        Admission.REFUSED_ID,
        CommandIntake.admission(WINDOW, changed, true, Optional.of(Binding.of(FIRST)), OPEN));
    var gap = CommandIntake.admission(AFTER_CLEANUP, SECOND, true, collision, OPEN);
    assertEquals(Admission.GAP, gap);
    assertFalse(gap.settlesSequence());
    assertFalse(gap.breaksPath(true));
    assertEquals(
        Admission.NO_PLACE, CommandIntake.admission(WINDOW, FIRST, true, Optional.empty(), full));
    assertEquals(
        Admission.RETURN_EXISTING,
        CommandIntake.admission(WINDOW, FIRST, true, Optional.of(Binding.of(FIRST)), full));
    for (var refusal :
        List.of(Admission.NO_PLACE, Admission.REFUSED_ID, Admission.EARLIER_STEP_FAILED)) {
      assertTrue(refusal.settlesSequence());
      assertTrue(refusal.breaksPath(true));
      assertFalse(refusal.breaksPath(false));
    }
  }

  @Test
  void finishInTheOriginalEpochBeforeInstallingAnEmptyEpoch() {
    var next = NINE.toBuilder().setRegionEpoch(2).build();
    var install = INSTALL.toBuilder().setInstalling(next).build();
    var wrong = TAKEOVER.toBuilder().setInstalling(next).build();
    assertFalse(CommandTransitions.installsSuccessor(EIGHT, next, true));
    assertTrue(CommandTransitions.installsSuccessor(SEVEN, EIGHT, true));
    assertTrue(CommandTransitions.installsSuccessor(EIGHT, next, false));
    assertEquals(
        Settle.CONFLICT, BatchTransitions.settle(Optional.of(INSTALL), wrong, Optional.empty()));
    assertEquals(
        Settle.CONFLICT, BatchTransitions.settle(Optional.empty(), wrong, Optional.empty()));
    var stored = Optional.of(LATE_SEND.getFirst().lasting());
    assertEquals(
        Settle.KEEP_ANSWERS, BatchTransitions.settle(Optional.of(INSTALL), LATE_EIGHT, stored));
    assertEquals(
        Finish.COMMIT,
        BatchTransitions.finish(
            new Progress(EIGHT, 9, OPEN_SEVEN.openId()), EIGHT, SEALED, false, stored));
    assertEquals(
        Settle.INSTALL_EMPTY,
        BatchTransitions.settle(Optional.of(LATE_EIGHT), install, Optional.empty()));
    assertEquals(10000, BatchTransitions.installedLastTick(Optional.of(SEVEN), EIGHT, 10000));
    var reset = BatchTransitions.installedLastTick(Optional.of(EIGHT), next, 10000);
    assertEquals(-1, reset);
    var zero = BATCH.toBuilder().setTurn(TURN.toBuilder().setOwner(next).setTickId(0)).build();
    zero = zero.toBuilder().setDigest(MoveBatchContract.digest(zero)).build();
    assertEquals(
        Apply.CHECK_AND_APPLY,
        BatchTransitions.apply(Optional.of(next), reset, zero, Optional.empty()));
    var pace = new CommandTransitions.ActorPace(10000, Optional.of(9999L));
    assertEquals(pace, pace.forEpoch(1, 1));
    assertEquals(-1, pace.forEpoch(1, 2).lastServedTick());
    assertEquals(
        0, CommandTransitions.firstStepTick(0, pace.forEpoch(1, 2).lastStepTick(), 1000, 250));
    assertEquals(State.NOT_APPLIED, CommandTransitions.onEpochChange(State.WAITING, true));
    assertThrows(
        IllegalStateException.class, () -> CommandTransitions.onEpochChange(State.WAITING, false));
    assertEquals(State.APPLIED, CommandTransitions.onEpochChange(State.APPLIED, false));
    assertThrows(
        IllegalStateException.class, () -> CommandTransitions.onEpochChange(State.IN_BATCH, true));
  }

  @Test
  void compactManifestBindsPlayerScopeOnceAndLeavesOutTraceIds() {
    assertEquals(125 + 219, MoveBatchContract.manifest(BATCH).length);
    var member = BATCH.getMembers(0);
    var retried =
        NORTH.toBuilder().setPlayer(NORTH.getPlayer().toBuilder().setRequestId("another")).build();
    var batch = BATCH.toBuilder().setMembers(0, member.toBuilder().setMove(retried)).build();
    assertArrayEquals(MoveBatchContract.manifest(BATCH), MoveBatchContract.manifest(batch));
    assertEquals(
        Settle.REPLAY,
        BatchTransitions.settle(
            Optional.of(TAKEOVER),
            TAKEOVER.toBuilder().setOpenBatch(batch).build(),
            Optional.of(LATE_SEND.getFirst().lasting())));
    for (var invalid :
        List.of(
            NORTH.toBuilder().clearContentFingerprint(),
            NORTH.toBuilder()
                .setPlayer(NORTH.getPlayer().toBuilder().setTenantId(REGION.getRegionId())),
            NORTH.toBuilder()
                .setPlayer(
                    NORTH.getPlayer().toBuilder().setGameInstanceId(REGION.getRegionId())))) {
      assertFalse(
          MoveBatchContract.valid(
              BATCH.toBuilder().setMembers(0, member.toBuilder().setMove(invalid)).build()));
    }
  }

  @Test
  void repeatedGroupReturnsTheSavedRecordOrADefiniteRefusalWithoutSettlingAgain() {
    var north = LOST_GROUP.getFirst();
    var east = LOST_GROUP.getLast();
    var broken = new Locked(SEVEN, Optional.of("1"), 1, 0, true, 1, 1);
    assertEquals(
        Admission.EARLIER_STEP_FAILED,
        CommandIntake.admission(WINDOW, north, true, Optional.empty(), broken));
    var next = new Locked(SEVEN, Optional.of("1"), 1, 1, true, 1, 1);
    assertEquals(
        Admission.ACCEPT, CommandIntake.admission(WINDOW, east, true, Optional.empty(), next));
    var settled = new Locked(SEVEN, Optional.of("1"), 1, 2, true, 0, 1);
    var records = Map.of(east.getCommandId(), Binding.of(east));
    for (int i = 0; i < LOST_GROUP.size(); i++) {
      var input = LOST_GROUP.get(i);
      var known = Optional.ofNullable(records.get(input.getCommandId()));
      var decision = CommandIntake.admission(WINDOW, input, true, known, settled);
      assertEquals(Admission.REPEATED, decision);
      assertFalse(decision.breaksPath(true));
      assertFalse(decision.settlesSequence());
      assertEquals(
          LOST_GROUP_ANSWERS.get(i), CommandIntake.repeatedAnswer(WINDOW, input, known, settled));
    }
    assertEquals(
        CommandIntake.RepeatAnswer.EXPIRED_UNKNOWN,
        CommandIntake.repeatedAnswer(AFTER_CLEANUP, east, Optional.empty(), settled));
    assertEquals(
        CommandIntake.RepeatAnswer.RETURN_EXISTING,
        CommandIntake.repeatedAnswer(AFTER_CLEANUP, east, Optional.of(Binding.of(east)), settled));
    assertEquals(
        CommandIntake.RepeatAnswer.REFUSED_ID,
        CommandIntake.repeatedAnswer(WINDOW, east, Optional.of(Binding.of(north)), settled));
    for (var row : List.of(OPEN, TRANSFERRED, next)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CommandIntake.repeatedAnswer(WINDOW, east, Optional.empty(), row));
    }
  }

  @Test
  void repeatedSequenceReturnsExactRetainedResultAfterDatabaseClockRollback() {
    var rolledBack =
        new CommandIntake.IdWindow(
            CREATED.minusSeconds(2), WINDOW.refuseBefore(), WINDOW.futureAllowance());
    var settled = new Locked(SEVEN, Optional.of("1"), 1, 1, true, 0, 0);
    var saved = Optional.of(Binding.of(FIRST));
    assertFalse(rolledBack.accepts(FIRST.getCommandId()));
    assertEquals(
        Admission.REPEATED, CommandIntake.admission(rolledBack, FIRST, true, saved, settled));
    assertEquals(
        CommandIntake.RepeatAnswer.RETURN_EXISTING,
        CommandIntake.repeatedAnswer(rolledBack, FIRST, saved, settled));
    assertEquals(
        CommandIntake.RepeatAnswer.REFUSED_ID,
        CommandIntake.repeatedAnswer(rolledBack, FIRST, Optional.empty(), settled));
    assertEquals(
        CommandIntake.RepeatAnswer.REFUSED_ID,
        CommandIntake.repeatedAnswer(rolledBack, FIRST, Optional.of(Binding.of(SECOND)), settled));
    var malformed = FIRST.toBuilder().setCommandId("not-a-canonical-v7").build();
    assertEquals(
        CommandIntake.RepeatAnswer.REFUSED_ID,
        CommandIntake.repeatedAnswer(rolledBack, malformed, saved, settled));
    var changed = FIRST.toBuilder().setNormalizedRequest(SECOND.getNormalizedRequest()).build();
    assertEquals(
        CommandIntake.RepeatAnswer.REFUSED_ID,
        CommandIntake.repeatedAnswer(rolledBack, changed, saved, settled));
    assertEquals(
        Admission.REFUSED_ID,
        CommandIntake.admission(rolledBack, FIRST, true, Optional.empty(), OPEN));
    assertThrows(
        IllegalArgumentException.class,
        () -> CommandIntake.repeatedAnswer(rolledBack, FIRST, saved, TRANSFERRED));
  }

  @Test
  void lateFinishNeedsItsPieceAndStartsASeparateResultWindow() {
    var keep = Duration.ofHours(2);
    var cutoff = CREATED.plusSeconds(14 * 60);
    var finish = CREATED.plus(Duration.ofHours(3));
    var now = new CommandIntake.IdWindow(finish, cutoff, Duration.ZERO);
    var later = new CommandIntake.IdWindow(finish.plus(keep), cutoff, Duration.ZERO);
    var old =
        new CommandIntake.HistoryPiece(cutoff, Optional.of(finish), false, false, false, false);
    assertFalse(old.canDrop(now, keep, true));
    assertFalse(old.canDrop(later, keep, false));
    assertTrue(old.canDrop(later, keep, true));
    for (var piece :
        List.of(
            new CommandIntake.HistoryPiece(
                cutoff.plusMillis(1), Optional.empty(), false, false, false, false),
            new CommandIntake.HistoryPiece(cutoff, Optional.empty(), true, false, false, false),
            new CommandIntake.HistoryPiece(cutoff, Optional.empty(), false, true, false, false),
            new CommandIntake.HistoryPiece(cutoff, Optional.empty(), false, false, true, false),
            new CommandIntake.HistoryPiece(cutoff, Optional.empty(), false, false, false, true))) {
      assertFalse(piece.canDrop(later, keep, true));
    }
  }

  @Test
  void repeatFinishRequiresAllTerminalMembersInOrder() {
    var one = new BatchTransitions.FinishedMember(0, NORTH.getCommandId());
    var two = new BatchTransitions.FinishedMember(1, OTHER.getCommandId());
    assertTrue(BatchTransitions.completeHistory(MIXED, List.of(one, two)));
    assertFalse(BatchTransitions.completeHistory(MIXED, List.of(two, one)));
    assertFalse(BatchTransitions.completeHistory(MIXED, List.of(one)));
    assertFalse(BatchTransitions.completeHistory(MIXED, List.of(one, one)));
    assertFalse(BatchTransitions.completeHistory(MIXED, List.of()));
  }

  @Test
  void worldKeepsOnlyLatestAndInstalledAnswers() {
    var five = SETTLED_FIVE.answers();
    var six = five.toBuilder().setBatchId("019d22d0-70cd-7845-82b7-1334e1ac9732").build();
    var seven = five.toBuilder().setBatchId("019d22d0-70cd-7845-82b7-1334e1ac9733").build();
    var empty = new BatchTransitions.WorldAnswers(Optional.empty(), Optional.empty());
    var slots = empty.afterInstallation(Optional.of(five)).afterApply(six).afterApply(seven);
    assertEquals(Optional.of(five), slots.find(five.getBatchId()));
    assertEquals(Optional.of(seven), slots.find(seven.getBatchId()));
    assertTrue(slots.find(six.getBatchId()).isEmpty());
    var next = slots.afterInstallation(Optional.empty());
    assertTrue(next.find(five.getBatchId()).isEmpty());
    assertEquals(Optional.of(seven), next.find(seven.getBatchId()));
  }

  @Test
  void onlyConfirmedServiceNoticesCanBeDeleted() {
    var service = CommandTransitions.NoticeRecipient.SERVICE;
    var connection = CommandTransitions.NoticeRecipient.CONNECTION;
    var entry =
        CommandNoticeEntry.newBuilder()
            .setCommandId(OTHER.getCommandId())
            .setState(State.APPLIED.name())
            .build();
    assertTrue(service.accepts(entry));
    assertFalse(service.accepts(entry.toBuilder().setHolder(HOLDER_A).build()));
    assertFalse(connection.accepts(entry));
    assertFalse(service.canDelete(false, true));
    assertTrue(service.canDelete(true, false));
    assertFalse(connection.canDelete(false, false));
    assertTrue(connection.canDelete(false, true));
  }

  @Test
  void aBreakReachesTheCurrentHolderWithoutRedirectingTheOldAnswer()
      throws com.google.protobuf.InvalidProtocolBufferException {
    var failed =
        CommandNoticeEntry.newBuilder()
            .setCommandId(NORTH.getCommandId())
            .setHolder(HOLDER_A)
            .setState(State.REFUSED.name())
            .setReason("WALL")
            .setBrokenPath(1)
            .build();
    var advance =
        CommandNoticeEntry.parseFrom(
            CommandNoticeEntry.newBuilder()
                .setHolder(HOLDER_B)
                .setBrokenPath(1)
                .build()
                .toByteArray());
    assertFalse(advance.hasCommandId());
    assertTrue(CommandTransitions.NoticeRecipient.CONNECTION.accepts(advance));
    assertFalse(
        CommandTransitions.NoticeRecipient.SERVICE.accepts(
            advance.toBuilder().clearHolder().build()));
    assertFalse(
        CommandTransitions.NoticeRecipient.CONNECTION.accepts(
            advance.toBuilder().clearBrokenPath().build()));
    assertFalse(
        CommandTransitions.NoticeRecipient.CONNECTION.accepts(
            advance.toBuilder().setState(State.REFUSED.name()).build()));
    assertFalse(CommandTransitions.shouldAnswer(failed, HOLDER_B, false));
    assertFalse(CommandTransitions.shouldAnswer(advance, HOLDER_B, false));
    assertEquals(1, CommandTransitions.pathAfterNotice(failed, HOLDER_B, 1));
    assertEquals(2, CommandTransitions.pathAfterNotice(advance, HOLDER_B, 1));
    assertEquals(2, CommandTransitions.pathAfterNotice(advance, HOLDER_B, 2));
    assertEquals(3, CommandTransitions.pathAfterNotice(advance, HOLDER_B, 3));
  }

  @Test
  void aNoticeSurvivesTransferWithoutRedirectingOrRepeatingAnAnswer()
      throws com.google.protobuf.InvalidProtocolBufferException {
    var failed =
        CommandNoticeEntry.newBuilder()
            .setCommandId(NORTH.getCommandId())
            .setHolder(HOLDER_A)
            .setState(State.REFUSED.name())
            .setReason("WALL")
            .setBrokenPath(1)
            .build();
    var applied =
        CommandNoticeEntry.newBuilder()
            .setCommandId(OTHER.getCommandId())
            .setHolder(HOLDER_B)
            .setState(State.APPLIED.name())
            .setResultVersion(7)
            .setRoomInstanceId(102)
            .build();
    var saved =
        TickNoticePayload.newBuilder().addEntries(failed).addEntries(applied).build().toByteArray();
    var notice = TickNoticePayload.parseFrom(saved);
    assertEquals(List.of(failed, applied), notice.getEntriesList());
    assertFalse(CommandTransitions.shouldAnswer(notice.getEntries(0), HOLDER_B, false));
    assertFalse(CommandTransitions.shouldAnswer(notice.getEntries(1), HOLDER_B, true));
    assertTrue(CommandTransitions.shouldAnswer(notice.getEntries(1), HOLDER_B, false));
    assertEquals(2, CommandTransitions.recordBreak(2, notice.getEntries(0).getBrokenPath()));
  }

  @Test
  void examinationAndFollowingItemAnswerFinishAfterSavedReplyRecovery() {
    var examine =
        NORTH.toBuilder()
            .clearDirection()
            .setAction(
                PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_EXAMINE).setItem("gauge"))
            .setPlace(GET_LAMP.getPlace())
            .build();
    var plan =
        MovePlan.newBuilder()
            .setMove(examine)
            .setCost(1)
            .setItem(ItemMutation.newBuilder().setExaminePlayer(""))
            .setPresentation(RegionalLine.newBuilder().setKind("EXAMINE"))
            .build();
    var first =
        ITEMS.getMembers(0).toBuilder()
            .setOrdinal(0)
            .setEffectId(BATCH.getMembers(0).getEffectId())
            .setMove(examine)
            .setMutation(plan.getItem())
            .build();
    var batch = ITEMS.toBuilder().addMembers(0, first).build();
    batch = batch.toBuilder().setDigest(ItemBatchContract.digest(batch)).build();
    var answered =
        PICKED_UP.toBuilder()
            .setDigest(batch.getDigest())
            .addAnswers(
                0,
                ItemAnswer.newBuilder()
                    .setOrdinal(first.getOrdinal())
                    .setEffectId(first.getEffectId())
                    .setCommandId(examine.getCommandId())
                    .setExamination("The gauge has a crack.")
                    .build())
            .build();

    assertTrue(ItemBatchContract.valid(batch));
    assertFalse(answered.getAnswers(0).hasApplied());
    assertTrue(answered.getAnswers(1).hasApplied());
    assertTrue(ItemBatchContract.answersMatch(batch, answered));

    var sealed =
        new Sealed(
            batch.getBatchId(), TURN, List.of(plan, PICKUP), Optional.empty(), Optional.of(batch));
    var current = new Progress(SEVEN, TURN.getTickId() - 1, Optional.of(sealed.id()));
    var stored = Optional.of(answered);
    assertEquals(
        Apply.RETURN_STORED,
        BatchTransitions.apply(Optional.of(SEVEN), TURN.getTickId(), batch, stored));
    assertEquals(
        Finish.COMMIT, BatchTransitions.finish(current, SEVEN, sealed, false, Optional.empty(), stored));
    assertEquals(
        Finish.RETURN_STORED,
        BatchTransitions.finish(current, SEVEN, sealed, true, Optional.empty(), stored));
  }

  @Test
  void bothParticipantsMustAnswerTheirExactOrderedSubsets() {
    var pick =
        PlanMovesRequest.newBuilder().setTurn(TURN).addMoves(NORTH).addMoves(GET_LAMP).build();
    var plans =
        PlanMovesResponse.newBuilder().setTurn(TURN).addPlans(ROUTE).addPlans(PICKUP).build();
    var both =
        new Sealed(
            BATCH.getBatchId(), TURN, plans.getPlansList(), Optional.of(BATCH), Optional.of(ITEMS));
    var current = new Progress(SEVEN, 9, Optional.of(both.id()));
    var world = Optional.of(LATE_SEND.getFirst().lasting());
    var entity = Optional.of(PICKED_UP);
    var waiting = Map.of(NORTH.getCommandId(), NORTH, GET_LAMP.getCommandId(), GET_LAMP);
    assertEquals(
        Seal.SEAL, BatchTransitions.seal(pick, plans, TURN, false, waiting, Optional.of(both)));
    assertEquals(
        Finish.COMMIT, BatchTransitions.finish(current, SEVEN, both, false, world, entity));
    assertEquals(Finish.REJECT, BatchTransitions.finish(current, SEVEN, both, false, world));
    assertEquals(
        Finish.REJECT,
        BatchTransitions.finish(current, SEVEN, both, false, Optional.empty(), entity));
    var changed =
        ITEMS.toBuilder()
            .setMembers(
                0,
                ITEMS.getMembers(0).toBuilder()
                    .setMutation(PICKUP.getItem().toBuilder().setExpectedVersion(2)))
            .build();
    assertFalse(ItemBatchContract.valid(changed));
    var other = changed.toBuilder().setDigest(ItemBatchContract.digest(changed)).build();
    assertEquals(Apply.CONFLICT, BatchTransitions.apply(Optional.of(SEVEN), 10, other, entity));
    assertEquals(
        Seal.REJECT,
        BatchTransitions.seal(
            pick,
            plans,
            TURN,
            false,
            waiting,
            Optional.of(
                new Sealed(both.id(), TURN, both.plans(), both.world(), Optional.of(other)))));
    var settle =
        RegionItemsServiceSettleRegionRequest.newBuilder()
            .setInstalling(EIGHT)
            .setOpenBatch(ITEMS)
            .build();
    assertEquals(
        Settle.RECORD_NEVER, BatchTransitions.settle(Optional.empty(), settle, Optional.empty()));
    assertEquals(Settle.KEEP_ANSWERS, BatchTransitions.settle(Optional.empty(), settle, entity));
    assertEquals(Settle.REPLAY, BatchTransitions.settle(Optional.of(settle), settle, entity));
  }
}
