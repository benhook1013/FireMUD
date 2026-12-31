package net.firedevops.firemud.common.command;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.LookDecision;
import net.firedevops.firemud.common.command.CommandTransitions.PrecedingStep;
import net.firedevops.firemud.common.command.CommandTransitions.Queued;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.CommandTransitions.Step;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamesession.v1.ActorPlace;
import net.firedevops.firemud.gamesession.v1.BrokenPathNotice;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.LookFloor;
import net.firedevops.firemud.gamesession.v1.LookWorkSpan;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;

/** Shared inputs and expected outcomes. No service, repository, clock or scheduler required. */
public final class RegionCommandExamples {
  private RegionCommandExamples() {}

  public static final CommandRegion REGION =
      CommandRegion.newBuilder()
          .setTenantId("70b2554a-0b39-44c4-bfba-f178f61dbb60")
          .setGameInstanceId("b0bb971f-df23-4db5-8a1f-e124c623b3bd")
          .setRegionId("fea57424-19c7-4815-88fe-d0aeaa70d59d")
          .build();
  public static final RegionOwner SEVEN = owner(7, "z");
  public static final RegionOwner EIGHT = owner(8, "a");
  public static final RegionOwner NINE = owner(9, "m");
  public static final CommandTurn TURN =
      CommandTurn.newBuilder().setOwner(SEVEN).setTickId(10).build();
  public static final PickedMove NORTH =
      PickedMove.newBuilder()
          .setPlayer(
              PlayerExecutionContext.newBuilder()
                  .setTenantId(REGION.getTenantId())
                  .setGameInstanceId(REGION.getGameInstanceId())
                  .setAccountId("55625289-7ebb-4eca-89ca-37fba9540203")
                  .setPlayableStateNamespaceId("7483072e-ecd0-40e7-944b-6717613421b2")
                  .setPlayableStateScope("SHARED")
                  .setCharacterId("799cef61-99db-423a-8a89-1c1a1379f550")
                  .setSessionId("1a549b4c-7163-4b19-8689-62ceb71c7ec5")
                  .setRealmId("92b04eab-9c2a-4043-8b9b-07851e651fc4")
                  .setRequestId("request-a"))
          .setCommandId("019d22d0-7000-7123-b212-ba52a08d9b04")
          .setCommandRevision(1)
          .setContentFingerprint(
              ByteString.copyFrom(
                  HexFormat.of()
                      .parseHex(
                          "d9a923e063dc1c883821f7d54f4558c05b0ede95838c25110c5240fd51c2e458")))
          .setBindingGeneration("1")
          .setActorOrder(1)
          .setDirection("NORTH")
          .build();
  public static final PickedMove EAST =
      NORTH.toBuilder()
          .setCommandId("019d22d0-7001-7123-b212-ba52a08d9b05")
          .setActorOrder(2)
          .setPlayer(NORTH.getPlayer().toBuilder().setRequestId("request-b"))
          .setContentFingerprint(
              ByteString.copyFrom(
                  HexFormat.of()
                      .parseHex(
                          "741823e88084e8dd3eb18b0c659390c54590aa58343931ea88b0210c92a2695e")))
          .setDirection("EAST")
          .build();
  public static final MovePlan ROUTE =
      MovePlan.newBuilder()
          .setMove(NORTH)
          .setCost(1)
          .setStepDelayMs(1000)
          .setRoute(
              MoveRoute.newBuilder()
                  .setFromRoomInstanceId(101)
                  .setFromLocationVersion(5)
                  .setExitId(301)
                  .setToRoomInstanceId(102)
                  .setLifecycleEpoch(1))
          .build();
  public static final MovePlan WALL =
      MovePlan.newBuilder()
          .setMove(EAST)
          .setCost(1)
          .setStepDelayMs(0)
          .setRefusalReason("WALL")
          .build();

  private static RegionOwner owner(long count, String fence) {
    return RegionOwner.newBuilder()
        .setRegion(REGION)
        .setRegionEpoch(1)
        .setOwnerCount(count)
        .setExecutorFence(fence)
        .build();
  }

  public static final PickedMove OTHER =
      NORTH.toBuilder()
          .setCommandId("019d22d0-7001-7178-b212-ba52a08d9b06")
          .setPlayer(
              NORTH.getPlayer().toBuilder()
                  .setCharacterId("cd48eeeb-0156-4147-9ece-bf3d3a67217e")
                  .setSessionId("52428d80-abdd-4394-957e-d42072a23961")
                  .setRequestId("request-other"))
          .build();
  public static final MovePlan OTHER_ROUTE = ROUTE.toBuilder().setMove(OTHER).build();

  // 1. The later command cannot inherit the cancelled command's plan.
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Cancellation(
      PlanMovesRequest pick,
      PlanMovesResponse plan,
      Map<String, PickedMove> waiting,
      List<MovePlan> sealed,
      long nextTick,
      MovePlan nextPlan) {
    public Cancellation {
      waiting = Map.copyOf(waiting);
      sealed = List.copyOf(sealed);
    }
  }

  public static final Cancellation CANCELLED =
      new Cancellation(
          PlanMovesRequest.newBuilder().setTurn(TURN).addMoves(NORTH).build(),
          PlanMovesResponse.newBuilder().setTurn(TURN).addPlans(ROUTE).build(),
          Map.of(EAST.getCommandId(), EAST),
          List.of(),
          10,
          WALL);

  public static final Cancellation PARTIAL =
      new Cancellation(
          CANCELLED.pick().toBuilder().addMoves(OTHER).build(),
          CANCELLED.plan().toBuilder().addPlans(OTHER_ROUTE).build(),
          Map.of(EAST.getCommandId(), EAST, OTHER.getCommandId(), OTHER),
          List.of(OTHER_ROUTE),
          11,
          WALL);

  private static ForwardedCommand forward(PickedMove move, long sequence) {
    return ForwardedCommand.newBuilder()
        .setExpectedOwner(SEVEN)
        .setPlayer(move.getPlayer())
        .setCommandId(move.getCommandId())
        .setContentFingerprint(move.getContentFingerprint())
        .setNormalizedRequest(ByteString.copyFromUtf8("v1:" + move.getDirection()))
        .setBindingGeneration("1")
        .setFrontEndGeneration(1)
        .setSessionSequence(sequence)
        .setPathNumber(1)
        .build();
  }

  public static final ForwardedCommand FIRST = forward(NORTH, 1);
  public static final ForwardedCommand SECOND = forward(EAST, 2);
  public static final Instant CREATED = Instant.ofEpochMilli(0x019d22d07000L);
  public static final CommandIntake.IdWindow WINDOW =
      new CommandIntake.IdWindow(
          CREATED.plusSeconds(1), CREATED.minus(Duration.ofHours(2)), Duration.ofSeconds(1));
  public static final CommandIntake.Locked OPEN =
      new CommandIntake.Locked(SEVEN, Optional.of("1"), 1, 0, true, 1, 0);

  // 2. The two saves compete for the same last place.
  public record Saves(List<ForwardedCommand> arrivals, int free, int accepted) {
    public Saves {
      arrivals = List.copyOf(arrivals);
    }
  }

  public static final Saves ONE_PLACE = new Saves(List.of(FIRST, SECOND), 1, 1);

  // 3. Both orders of the late send and the takeover use the exact same sealed bytes.
  public static final MoveBatch BATCH =
      MoveBatch.newBuilder()
          .setTurn(TURN)
          .setBatchId("019d22d0-70cd-7845-82b7-1334e1ac9731")
          .addMembers(
              SealedMove.newBuilder()
                  .setOrdinal(0)
                  .setEffectId("019d22d0-70ce-7483-8cf3-d62830f582a8")
                  .setMove(NORTH)
                  .setRoute(ROUTE.getRoute()))
          .setDigest("sha256:d9f8083422be4517e901652ba4ddcdb153601c74ee173f23b422d3f1ae69c0e7")
          .build();
  // Two distinct actors in the same turn. Each participant sees just one member.
  public static final PickedMove GET_LAMP =
      OTHER.toBuilder()
          .clearDirection()
          .setAction(PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_GET).setItem("lamp"))
          .setPlace(
              ActorPlace.newBuilder()
                  .setRoomInstanceId(101)
                  .setLocationVersion(3)
                  .setLifecycleEpoch(1))
          .build();

  public static final MovePlan PICKUP =
      MovePlan.newBuilder()
          .setMove(GET_LAMP)
          .setCost(1)
          .setItem(
              ItemMutation.newBuilder()
                  .setKindId("2555eb2a-240b-4a14-92e3-ce58c0303516")
                  .setItemId("019d22d0-7000-789a-8152-bb3a0aa51645")
                  .setQuantity(1)
                  .setExpectedVersion(0)
                  .setExpectedHolder(ItemFact.Holder.HOLDER_GROUND))
          .setPresentation(
              RegionalLine.newBuilder()
                  .setKind("GET")
                  .setActor("Bryn")
                  .setItem("a brass lamp")
                  .setQuantity(1))
          .build();

  public static final ItemBatch ITEMS = items();

  private static ItemBatch items() {
    var batch =
        ItemBatch.newBuilder()
            .setTurn(TURN)
            .setBatchId(BATCH.getBatchId())
            .addMembers(
                SealedItem.newBuilder()
                    .setOrdinal(1)
                    .setEffectId("019d22d0-70ce-7483-8cf3-d62830f582a9")
                    .setMove(GET_LAMP)
                    .setMutation(PICKUP.getItem()))
            .build();
    return batch.toBuilder().setDigest(ItemBatchContract.digest(batch)).build();
  }

  public static final ItemBatchAnswers PICKED_UP =
      ItemBatchAnswers.newBuilder()
          .setBatchId(ITEMS.getBatchId())
          .setDigest(ITEMS.getDigest())
          .addAnswers(
              ItemAnswer.newBuilder()
                  .setOrdinal(1)
                  .setEffectId(ITEMS.getMembers(0).getEffectId())
                  .setCommandId(GET_LAMP.getCommandId())
                  .setApplied(Empty.getDefaultInstance()))
          .build();

  public static final SettleRegionRequest INSTALL =
      SettleRegionRequest.newBuilder()
          .setInstalling(SEVEN)
          .setNothingForWorld(Empty.getDefaultInstance())
          .build();
  public static final SettleRegionRequest TAKEOVER =
      SettleRegionRequest.newBuilder().setInstalling(NINE).setOpenBatch(BATCH).build();

  private static MoveBatchAnswers answers(MoveAnswer.Builder answer) {
    return MoveBatchAnswers.newBuilder()
        .setBatchId(BATCH.getBatchId())
        .setDigest(BATCH.getDigest())
        .addAnswers(
            answer
                .setOrdinal(0)
                .setEffectId(BATCH.getMembers(0).getEffectId())
                .setCommandId("019d22d0-7000-7123-b212-ba52a08d9b04"))
        .build();
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Race(boolean applyFirst, MoveBatchAnswers lasting) {}

  public static final List<Race> LATE_SEND =
      List.of(
          new Race(true, answers(MoveAnswer.newBuilder().setAppliedVersion(6))),
          new Race(false, answers(MoveAnswer.newBuilder().setNever(Empty.getDefaultInstance()))));

  // 4. The missing owner eventually tries to settle the same batch.
  public static final SettleRegionRequest LATE_EIGHT =
      TAKEOVER.toBuilder().setInstalling(EIGHT).build();

  // 5. An empty queue does not clear the actor's pace.
  public record Walking(
      long lastStep,
      long nextTick,
      int delayMs,
      int tickMs,
      long firstTick,
      long lookTick,
      boolean lookWaits) {}

  public static final Walking EMPTY_QUEUE = new Walking(10, 11, 1000, 250, 14, 12, false);

  // 6. The wall affects later place-dependent work only.
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Failure(
      MovePlan failedStep, long brokenPath, Map<String, Queued> waiting, List<String> dropped) {
    public Failure {
      waiting = Map.copyOf(waiting);
      dropped = List.copyOf(dropped);
    }
  }

  public static final Failure FAILED_EAST =
      new Failure(
          WALL,
          1,
          Map.of(
              "HIT", new Queued(State.WAITING, 1, true),
              "DRINK", new Queued(State.WAITING, 1, false)),
          List.of("HIT"));

  // 7. One idle boundary, two different last-work ticks, one floor.
  public static final ResolveRegionLookRequest LOOK =
      ResolveRegionLookRequest.newBuilder()
          .setPlayer(NORTH.getPlayer())
          .setFloor(
              LookFloor.newBuilder()
                  .setRegion(REGION)
                  .setRegionEpoch(1)
                  .setRoomInstanceId(101)
                  .setCommittedTick(9))
          .setWorld(LookWorkSpan.newBuilder().setLastWorkTick(8).setNoLaterWorkThroughTick(9))
          .setEntity(LookWorkSpan.newBuilder().setLastWorkTick(3).setNoLaterWorkThroughTick(9))
          .build();

  // 8. Losing the executor is distinct from losing the connection holder.
  public record Loss(HolderEvidence holder, Disposition expected, State command) {}

  public static final List<Loss> LOST_OWNER =
      List.of(
          new Loss(HolderEvidence.SERVED, Disposition.KEEP, State.WAITING),
          new Loss(HolderEvidence.GONE, Disposition.KEEP, State.WAITING),
          new Loss(HolderEvidence.CRASHED, Disposition.KEEP, State.WAITING));

  // 9. This is a real batch and a finished tick even with zero World members.
  public record LocalBatch(List<MovePlan> sealed, int worldCalls, List<State> results) {
    public LocalBatch {
      sealed = List.copyOf(sealed);
      results = List.copyOf(results);
    }
  }

  public static final LocalBatch ALL_REFUSED =
      new LocalBatch(List.of(WALL), 0, List.of(State.REFUSED));

  // 10. A skipped group and a lost reply both block the next group.
  public static final List<CommandIntake.PreviousGroup> BLOCKING_GROUPS =
      List.of(CommandIntake.PreviousGroup.SKIPPED, CommandIntake.PreviousGroup.UNKNOWN);

  // 11. Only the expected owner changes on a definite routing retry.
  public static final ForwardedCommand REROUTED = FIRST.toBuilder().setExpectedOwner(NINE).build();

  // 12. A later HIT that is already due cannot overtake a paced step.
  public record Candidate(String command, boolean head, long firstTick, boolean eligible) {}

  public static final List<Candidate> AT_TWELVE =
      List.of(new Candidate("EAST", true, 14, false), new Candidate("HIT", false, 11, false));

  // 13. A local refusal and another actor's move. World sees ordinal 1 only.
  public static final MovePlan LOCAL = WALL.toBuilder().setMove(NORTH).build();
  public static final MoveBatch SUBSET = mixedSubset();

  private static MoveBatch mixedSubset() {
    var batch =
        BATCH.toBuilder()
            .setBatchId("019d22d0-70cd-7845-82b7-1334e1ac9732")
            .setMembers(
                0,
                BATCH.getMembers(0).toBuilder()
                    .setMove(OTHER)
                    .setOrdinal(1)
                    .setEffectId("019d22d0-70ce-7483-8cf3-d62830f582a9"))
            .build();
    return batch.toBuilder().setDigest(MoveBatchContract.digest(batch)).build();
  }

  public static final BatchTransitions.Sealed MIXED =
      new BatchTransitions.Sealed(
          SUBSET.getBatchId(), TURN, List.of(LOCAL, OTHER_ROUTE), Optional.of(SUBSET));
  public static final List<Race> MIXED_SEND =
      LATE_SEND.stream()
          .map(race ->
              new Race(
                  race.applyFirst(),
                  race.lasting().toBuilder()
                      .setBatchId(SUBSET.getBatchId())
                      .setDigest(SUBSET.getDigest())
                      .setAnswers(
                          0,
                          race.lasting().getAnswers(0).toBuilder()
                              .setOrdinal(1)
                              .setCommandId(OTHER.getCommandId())
                              .setEffectId(SUBSET.getMembers(0).getEffectId()))
                      .build()))
          .toList();

  // 14. A late finish must return the stored result and leave new work alone.
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Repeat(
      BatchTransitions.Progress progress, PickedMove waiting, BatchTransitions.Finish expected) {}

  public static final Repeat REPEATED =
      new Repeat(
          new BatchTransitions.Progress(NINE, 10, Optional.empty()),
          EAST,
          BatchTransitions.Finish.RETURN_STORED);

  // 15. Same path before the notice, fresh path after it.
  public static final ForwardedCommand AFTER_NOTICE =
      SECOND.toBuilder()
          .setPathNumber(2)
          .setCommandId("019d22d0-7002-7123-b212-ba52a08d9b07")
          .setSessionSequence(3)
          .build();

  // 16. The saved step survives, the old connection cannot save new input.
  public static final CommandIntake.Locked TRANSFERRED =
      new CommandIntake.Locked(SEVEN, Optional.of("2"), 2, 0, true, 1, 0);

  // 17. Even without a receipt, neither old ID can create new work.
  public static final CommandIntake.IdWindow AFTER_CLEANUP =
      new CommandIntake.IdWindow(
          CREATED.plus(Duration.ofHours(4)),
          CREATED.plus(Duration.ofHours(2)),
          WINDOW.futureAllowance());
  public static final long LATER_WORLD_TICK = 15;

  // 18. Each save and finish changes the preceding steps seen by LOOK.
  public record LookBarrier(
      List<PrecedingStep> steps, long nextTick, LookDecision expected, long room) {
    public LookBarrier {
      steps = List.copyOf(steps);
    }
  }

  public static final List<LookBarrier> NORTH_EAST_LOOK =
      List.of(
          new LookBarrier(
              List.of(new PrecedingStep(Step.UNSAVED, 0), new PrecedingStep(Step.UNSAVED, 0)),
              10,
              LookDecision.WAIT,
              0),
          new LookBarrier(
              List.of(new PrecedingStep(Step.SEALED, 10), new PrecedingStep(Step.WAITING, 11)),
              10,
              LookDecision.WAIT,
              0),
          new LookBarrier(
              List.of(new PrecedingStep(Step.FINISHED, 10), new PrecedingStep(Step.WAITING, 14)),
              11,
              LookDecision.READ,
              102));

  public static final CommandHolder HOLDER_A =
      CommandHolder.newBuilder()
          .setSessionId(FIRST.getPlayer().getSessionId())
          .setBindingGeneration("1")
          .setFrontEndGeneration(1)
          .build();

  // 19. Repeated notice of NORTH's failure cannot advance EAST's path.
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record LateNotice(
      long currentPath, BrokenPathNotice north, BrokenPathNotice east, Queued south) {}

  public static final LateNotice LATE_NOTICE =
      new LateNotice(
          2,
          BrokenPathNotice.newBuilder().setHolder(HOLDER_A).setBrokenPath(1).build(),
          BrokenPathNotice.newBuilder().setHolder(HOLDER_A).setBrokenPath(2).build(),
          new Queued(State.WAITING, 2, true));

  // 20. A's saved work now belongs to B, but the return address stays A.
  public static final CommandHolder HOLDER_B =
      HOLDER_A.toBuilder()
          .setBindingGeneration("2")
          .setSessionId("94f09289-cd11-4db1-a1e0-9e328919ef67")
          .setFrontEndGeneration(2)
          .build();

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record HolderReply(
      CommandHolder asked, Optional<CommandHolder> current, Disposition expected) {}

  public static final List<HolderReply> GONE =
      List.of(
          new HolderReply(HOLDER_A, Optional.empty(), Disposition.WAIT),
          new HolderReply(HOLDER_A, Optional.of(HOLDER_B), Disposition.ASK_HOLDER),
          new HolderReply(HOLDER_B, Optional.of(HOLDER_B), Disposition.KEEP));

  // 21. The clock has gone back since cleanup committed its new cutoff.
  public static final CommandIntake.IdWindow RESUMED_SAVE =
      new CommandIntake.IdWindow(
          WINDOW.databaseNow(), AFTER_CLEANUP.refuseBefore(), WINDOW.futureAllowance());

  // 22. Owner 9 still needs its Settle result for 5 after applying 6 and 7.
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  public record Retained(
      SettleRegionRequest install, MoveBatchAnswers answers, List<Long> laterTicks) {
    public Retained {
      laterTicks = List.copyOf(laterTicks);
    }
  }

  private static Retained retained() {
    var five = BATCH.toBuilder().setTurn(TURN.toBuilder().setTickId(5)).build();
    five = five.toBuilder().setDigest(MoveBatchContract.digest(five)).build();
    return new Retained(
        TAKEOVER.toBuilder().setOpenBatch(five).build(),
        LATE_SEND.getFirst().lasting().toBuilder().setDigest(five.getDigest()).build(),
        List.of(6L, 7L));
  }

  public static final Retained SETTLED_FIVE = retained();

  // 23. A lost group reply includes a refusal without a row and a saved step on a new path.
  public static final List<ForwardedCommand> LOST_GROUP =
      List.of(FIRST, SECOND.toBuilder().setPathNumber(2).build());
  public static final List<CommandIntake.RepeatAnswer> LOST_GROUP_ANSWERS =
      List.of(
          CommandIntake.RepeatAnswer.REFUSED_NEVER_SAVED,
          CommandIntake.RepeatAnswer.RETURN_EXISTING);
}
