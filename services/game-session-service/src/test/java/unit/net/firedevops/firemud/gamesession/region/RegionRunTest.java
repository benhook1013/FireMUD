package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.REGION;
import static net.firedevops.firemud.common.command.RegionCommandExamples.ROUTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.Empty;
import io.grpc.Deadline;
import io.grpc.Status;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Installed;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.region.RegionRun.Phase;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class RegionRunTest {
  private final RegionCommands db = mock(RegionCommands.class);
  private final RegionCommands.Recovery recovery = mock(RegionCommands.Recovery.class);
  private final RegionSessions sessions = mock(RegionSessions.class);
  private final RegionLeases leases = mock(RegionLeases.class);
  private final RegionLeases.Lease lease = mock(RegionLeases.Lease.class);
  private final RegionCalls calls = mock(RegionCalls.class);
  private final AtomicLong time = new AtomicLong();
  private final RegionRun.Services services =
      new RegionRun.Services(
          db,
          recovery,
          leases,
          sessions,
          calls,
          new RegionSettings(250, 80, 60000, 4, 1, 2, 2, 3, 256, 64, 4),
          time::get);

  private enum Stop {
    PICK,
    PLAN,
    SEAL,
    APPLY,
    FINISH
  }

  private static final class Crash extends Error {}

  private Stop stop;
  private int count = 1;
  private boolean refuse;
  private boolean loseReply;
  private Phase unavailable;
  private final AtomicLong resumeAt = new AtomicLong();
  private int applications;
  private RegionOwner installed;
  private Sealed open;
  private MoveBatchAnswers stored;
  private volatile long lastTick = -1;
  private String outcome;

  RegionRunTest() {
    when(leases.acquire(any(), anyLong(), anyLong())).thenReturn(Optional.of(lease));
    when(lease.current()).thenReturn(true);
    when(lease.correlation()).thenReturn("correlation");
    when(recovery.install(any(), any(), anyString()))
        .thenAnswer(i -> {
          installed = i.getArgument(1);
          return new Installed(lastTick, Optional.ofNullable(open));
        });
    when(recovery.targets())
        .thenAnswer(i ->
            List.of(
                new Target(
                    installed.getRegion(),
                    installed.getRegionEpoch(),
                    Optional.of(installed),
                    250)));
    when(recovery.activate(any(), any())).thenReturn(true);
    when(recovery.reserveRetry(any(), anyString()))
        .thenReturn(new RegionCommands.Retry(2, 0, false));
    when(calls.settle(any(), any()))
        .thenAnswer(i -> {
          checkCallLimit(i.getArgument(1));
          checkOutage(Phase.SETTLE);
          SettleRegionRequest request = i.getArgument(0);
          var reply = SettleRegionResponse.newBuilder();
          if (request.hasNothingForWorld())
            return reply.setInstalledWithoutMoves(Empty.getDefaultInstance()).build();
          assertThat(request.getOpenBatch()).isEqualTo(open.world().orElseThrow());
          if (stored == null) stored = answers(request.getOpenBatch(), true);
          return reply.setSettled(stored).build();
        });
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          checkOutage(Phase.DUE);
          List<CommandTurn> due = i.getArgument(0);
          var picks = new HashMap<CommandTurn, PlanMovesRequest>();
          for (var turn : due) {
            var pick = PlanMovesRequest.newBuilder().setTurn(turn);
            for (int n = 0; n < count; n++) {
              pick.addMoves(
                  NORTH.toBuilder()
                      .setCommandId("019d22d0-7000-7123-b212-%012d".formatted(n))
                      .setPlayer(
                          NORTH.getPlayer().toBuilder()
                              .setTenantId(turn.getOwner().getRegion().getTenantId())
                              .setGameInstanceId(turn.getOwner().getRegion().getGameInstanceId())
                              .setCharacterId(UUID.randomUUID().toString())));
            }
            picks.put(turn, pick.build());
          }
          crash(Stop.PICK);
          return picks;
        });
    when(calls.plan(any(), any()))
        .thenAnswer(i -> {
          checkCallLimit(i.getArgument(1));
          checkOutage(Phase.PLAN);
          var response = plan(i.getArgument(0), refuse);
          crash(Stop.PLAN);
          return response;
        });
    when(db.seal(any(), any()))
        .thenAnswer(i -> {
          PlanMovesRequest picked = i.getArgument(0);
          if (!picked.getTurn().getOwner().equals(installed))
            throw new IllegalStateException("stale");
          open = seal(i.getArgument(1));
          crash(Stop.SEAL);
          return Optional.of(open);
        });
    when(calls.apply(any(), any(), anyBoolean()))
        .thenAnswer(i -> {
          checkCallLimit(i.getArgument(1));
          ApplyMoveBatchRequest request = i.getArgument(0);
          var batch = request.getBatch();
          assertThat(batch).isEqualTo(open.world().orElseThrow());
          if (stored == null) {
            applications++;
            stored = answers(batch, false);
          }
          crash(Stop.APPLY);
          checkOutage(Phase.APPLY);
          if (loseReply) throw new IllegalStateException("reply lost");
          return ApplyMoveBatchResponse.newBuilder().setStored(stored).build();
        });
    when(db.finish(any(), any(), any()))
        .thenAnswer(i -> finish(i.getArgument(0), i.getArgument(2)));
    when(recovery.finish(any(), any(), any()))
        .thenAnswer(i -> finish(i.getArgument(0), i.getArgument(2)));
  }

  private static void checkCallLimit(Deadline limit) {
    assertThat(limit.timeRemaining(TimeUnit.MILLISECONDS)).isBetween(1000L, 2000L);
  }

  private void checkOutage(Phase at) {
    if (at == unavailable && time.get() < resumeAt.get()) {
      if (at == Phase.PLAN) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
      throw Status.UNAVAILABLE.asRuntimeException();
    }
  }

  private void crash(Stop at) {
    if (stop == at) throw new Crash();
  }

  private List<RegionCommands.Outcome> finish(
      RegionOwner writer, Optional<MoveBatchAnswers> results) {
    assertThat(writer).isEqualTo(installed);
    assertThat(results).isEqualTo(Optional.ofNullable(stored));
    outcome =
        results.isEmpty()
            ? "refused"
            : results.get().getAnswers(0).hasNever() ? "never" : "applied";
    lastTick = open.turn().getTickId();
    open = null;
    crash(Stop.FINISH);
    return List.of();
  }

  static PlanMovesResponse plan(PlanMovesRequest request, boolean refuse) {
    var planned = PlanMovesResponse.newBuilder().setTurn(request.getTurn());
    for (var move : request.getMovesList()) {
      var plan = ROUTE.toBuilder().setMove(move);
      if (refuse) plan.setRefusalReason("WALL").setStepDelayMs(0);
      planned.addPlans(plan);
    }
    return planned.build();
  }

  static Sealed seal(PlanMovesResponse planned) {
    var id = UUID.randomUUID().toString();
    var world = MoveBatch.newBuilder().setTurn(planned.getTurn()).setBatchId(id);
    for (int i = 0; i < planned.getPlansCount(); i++) {
      var plan = planned.getPlans(i);
      if (plan.hasRoute())
        world.addMembers(
            SealedMove.newBuilder()
                .setOrdinal(i)
                .setMove(plan.getMove())
                .setRoute(plan.getRoute())
                .setEffectId("019d22d0-7000-7123-a211-%012d".formatted(i)));
    }
    world.setDigest(MoveBatchContract.digest(world.build()));
    return new Sealed(
        id,
        planned.getTurn(),
        planned.getPlansList(),
        world.getMembersCount() == 0 ? Optional.empty() : Optional.of(world.build()));
  }

  static MoveBatchAnswers answers(MoveBatch batch, boolean never) {
    var result =
        MoveBatchAnswers.newBuilder().setBatchId(batch.getBatchId()).setDigest(batch.getDigest());
    for (var member : batch.getMembersList()) {
      var answer =
          MoveAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setCommandId(member.getMove().getCommandId())
              .setEffectId(member.getEffectId());
      if (never) answer.setNever(Empty.getDefaultInstance());
      else answer.setAppliedVersion(member.getRoute().getFromLocationVersion() + 1);
      result.addAnswers(answer);
    }
    return result.build();
  }

  private RegionRun start(CommandRegion region) {
    var prior = Optional.ofNullable(installed).filter(o -> o.getRegion().equals(region));
    var run = new RegionRun(new Target(region, 1, prior, 250), services, time.get());
    run.run();
    run.run();
    return run;
  }

  private static void tick(RegionRun region) {
    RegionRun.select(List.of(region));
    if (region.phase == Phase.PLAN) region.run();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 50})
  void oneReadTwoSavesAndOneCallEachForWorkingTick(int moves) {
    count = moves;
    var run = start(REGION);
    tick(run);
    assertThat(outcome).isEqualTo("applied");
    assertThat(stored.getAnswersCount()).isEqualTo(moves);
    assertThat(run.turn().getTickId()).isOne();
    verify(db).pickOrAdvance(any(), eq(services.settings().budget()));
    verify(db).seal(any(), any());
    verify(db).finish(any(), any(), any());
    verify(calls).plan(any(), any());
    verify(calls).apply(any(), any(), anyBoolean());
    verify(sessions, never()).deliver(any());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 100})
  void oneIdleTransactionWithoutPlanning(int regions) {
    count = 0;
    var runs =
        java.util.stream.IntStream.range(0, regions)
            .mapToObj(
                i -> start(REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build()))
            .toList();
    clearInvocations(lease);
    RegionRun.select(runs);
    verify(lease, never()).current();
    assertThat(runs).allSatisfy(run -> assertThat(run.turn().getTickId()).isOne());
    verify(db).pickOrAdvance(any(), any());
    verify(calls, never()).plan(any(), any());
  }

  @Test
  void ambiguousIdleCommitRetriesEachTurnWithoutRepickingTheWholeGroup() {
    var first = start(REGION);
    var second = start(REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build());
    var turns = List.of(first.turn(), second.turn());
    var observed = new java.util.ArrayList<List<CommandTurn>>();
    doAnswer(
            i -> {
              List<CommandTurn> due = i.getArgument(0);
              observed.add(due);
              if (observed.size() == 1) throw new IllegalStateException("lost idle commit");
              var turn = due.getFirst();
              return java.util.Map.of(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
            })
        .when(db)
        .pickOrAdvance(any(), any());
    RegionRun.select(List.of(first, second));
    assertThat(first.isolated && second.isolated).isTrue();
    time.set(TimeUnit.MILLISECONDS.toNanos(3));
    RegionRun.select(List.of(first));
    RegionRun.select(List.of(second));
    assertThat(observed)
        .containsExactly(turns, List.of(turns.getFirst()), List.of(turns.getLast()));
    assertThat(first.turn().getTickId()).isOne();
    assertThat(second.turn().getTickId()).isOne();
    assertThat(first.isolated || second.isolated).isFalse();
    verify(calls, never()).plan(any(), any());
  }

  @ParameterizedTest
  @EnumSource(Stop.class)
  void restartAtEachBoundaryConvergesUnderNextOwner(Stop at) {
    stop = at;
    var before = start(REGION);
    assertThatThrownBy(() -> tick(before)).isInstanceOf(Crash.class);
    stop = null;
    var after = start(REGION);
    if (lastTick == -1) tick(after);
    assertThat(lastTick).isZero();
    assertThat(installed.getOwnerCount()).isEqualTo(2);
    assertThat(outcome).isEqualTo(at == Stop.SEAL ? "never" : "applied");
    assertThat(applications).isEqualTo(at == Stop.SEAL ? 0 : 1);
    assertThat(open).isNull();
  }

  @Test
  void noServingLeaseIsPublishedUntilOpenBatchFinishesAndHoldersResolve() {
    var before = start(REGION);
    stop = Stop.SEAL;
    assertThatThrownBy(() -> tick(before)).isInstanceOf(Crash.class);
    stop = null;
    var successor =
        new RegionRun(new Target(REGION, 1, Optional.of(installed), 250), services, time.get());
    successor.run();
    assertThat(open).isNull();
    assertThat(outcome).isEqualTo("never");
    verify(lease, never()).activated(installed);
    successor.run();
    verify(lease).activated(installed);
    successor.retire();
    verify(lease).retire();
  }

  @ParameterizedTest
  @CsvSource({"100,false", "250,false", "250,true"})
  void finishAtTheOldCadenceWithoutAdmittingAnOldEpochAfterRecovery(
      int newInterval, boolean priorFinishes) {
    var before = start(REGION);
    stop = Stop.SEAL;
    assertThatThrownBy(() -> tick(before)).isInstanceOf(Crash.class);
    stop = null;
    var nextSettings = new RegionSettings(newInterval, 80, 60000, 4, 1, 2, 2, 3, 256, 64, 4);
    var nextServices =
        new RegionRun.Services(db, recovery, leases, sessions, calls, nextSettings, time::get);
    var discovered = new Target(REGION, 1, Optional.of(installed), 250, false, true);
    var recovering = new RegionRun(discovered, nextServices, time.get());
    if (priorFinishes) {
      stored = answers(open.world().orElseThrow(), false);
      finish(installed, Optional.of(stored));
    }
    recovering.run();
    assertThat(open).isNull();
    assertThat(outcome).isEqualTo(priorFinishes ? "applied" : "never");
    doAnswer(i -> List.of(new Target(REGION, 2, Optional.of(installed), newInterval)))
        .when(recovery)
        .targets();
    recovering.run();
    assertThat(recovering.lost()).isTrue();
    verify(recovery, never()).activate(eq(installed), any());
    verify(lease, never()).activated(installed);
  }

  @Test
  void takeoverRechecksTheAssignmentWhenActivationHasToWait() {
    start(REGION);
    var run = new RegionRun(new Target(REGION, 1, Optional.of(installed), 250), services, 0);
    run.run();
    when(recovery.activate(eq(installed), any())).thenReturn(false, true);
    run.run();
    assertThat(run.phase).isEqualTo(Phase.HOLDERS);
    doAnswer(i -> List.of(new Target(REGION, 2, Optional.of(installed), 250)))
        .when(recovery)
        .targets();
    time.set(run.retryAt);
    run.run();
    assertThat(run.lost()).isTrue();
    verify(recovery).activate(eq(installed), any());
    verify(lease, never()).activated(installed);
  }

  @Test
  void settleAndFinishLocalRefusalsWithoutAnyApply() {
    refuse = true;
    stop = Stop.SEAL;
    var before = start(REGION);
    assertThatThrownBy(() -> tick(before)).isInstanceOf(Crash.class);
    stop = null;
    start(REGION);
    assertThat(outcome).isEqualTo("refused");
    verify(calls, never()).apply(any(), any(), anyBoolean());
  }

  @Test
  void pausedWriterCannotSealAfterAnotherOwnerInstalls() {
    var before = start(REGION);
    RegionRun.select(List.of(before));
    var successor = start(REGION);
    before.run();
    assertThat(before.lost()).isTrue();
    assertThat(open).isNull();
    tick(successor);
    assertThat(applications).isOne();
    assertThat(outcome).isEqualTo("applied");
  }

  @Test
  void retryTheSameTickAfterEveryPickedCommandWasCancelled() {
    doAnswer(i -> Optional.empty()).when(db).seal(any(), any());
    var run = start(REGION);
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.DUE);
    assertThat(run.turn().getTickId()).isZero();
    verify(calls, never()).apply(any(), any(), anyBoolean());
    count = 0;
    tick(run);
    assertThat(run.turn().getTickId()).isOne();
  }

  @Test
  void swappedWorldAnswersLeaveTheBatchOpen() {
    count = 2;
    var run = start(REGION);
    when(lease.renew()).thenReturn(false);
    doAnswer(
            i -> {
              ApplyMoveBatchRequest request = i.getArgument(0);
              var evidence = answers(request.getBatch(), false);
              run.renew();
              return ApplyMoveBatchResponse.newBuilder()
                  .setStored(
                      evidence.toBuilder()
                          .clearAnswers()
                          .addAllAnswers(evidence.getAnswersList().reversed()))
                  .build();
            })
        .when(calls)
        .apply(any(), any(), anyBoolean());
    tick(run);
    verify(recovery).stall(installed, "unproven apply");
    assertThat(run.lost()).isTrue();
    assertThat(run.phase).isEqualTo(Phase.STALL);
    assertThat(open).isNotNull();
    assertThat(outcome).isNull();
  }

  @Test
  void lostLeaseAndFailedStallRetryOnlyTheOwnerCheckedWrite() {
    var run = start(REGION);
    doAnswer(
            i -> {
              run.retire();
              return ApplyMoveBatchResponse.getDefaultInstance();
            })
        .when(calls)
        .apply(any(), any(), anyBoolean());
    doThrow(sql("55P03")).doNothing().when(recovery).stall(any(), anyString());
    tick(run);
    verify(recovery).stall(installed, "unproven apply");
    assertThat(run.lost()).isTrue();
    assertThat(run.retryAt).isEqualTo(TimeUnit.MILLISECONDS.toNanos(250));
    assertThat(run.retryingStall(new Target(REGION, 1, Optional.of(installed), 250, false, true)))
        .isTrue();
    time.set(run.retryAt);
    run.run();
    verify(recovery, times(2)).stall(installed, "unproven apply");
    assertThat(run.dispatchable()).isFalse();
    verify(calls).apply(any(), any(), anyBoolean());
    assertThat(open).isNotNull();
    assertThat(outcome).isNull();
  }

  @Test
  void contradictorySettlementIsRecordedBeforeTheNextPulse() {
    var first = start(REGION);
    stop = Stop.SEAL;
    assertThatThrownBy(() -> tick(first)).isInstanceOf(Crash.class);
    var next =
        new RegionRun(new Target(REGION, 1, Optional.of(installed), 250, false, true), services, 0);
    doAnswer(i -> SettleRegionResponse.getDefaultInstance()).when(calls).settle(any(), any());
    next.run();
    verify(recovery).stall(installed, "unproven settlement");
    verify(recovery, never()).finish(any(), any(), any());
    assertThat(open).isNotNull();
    assertThat(next.lost()).isTrue();
  }

  @Test
  void retryLostApplyWithSameDigestAndNoNewSeal() {
    loseReply = true;
    var run = start(REGION);
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.APPLY);
    assertThat(run.retryAt).isEqualTo(TimeUnit.MILLISECONDS.toNanos(250));
    loseReply = false;
    time.set(run.retryAt);
    run.run();
    assertThat(outcome).isEqualTo("applied");
    assertThat(applications).isOne();
    var sent = ArgumentCaptor.forClass(ApplyMoveBatchRequest.class);
    verify(calls, times(2)).apply(sent.capture(), any(), anyBoolean());
    verify(calls).apply(any(), any(), eq(false));
    verify(calls).apply(any(), any(), eq(true));
    verify(recovery).finish(any(), any(), any());
    assertThat(sent.getAllValues().getFirst()).isEqualTo(sent.getAllValues().getLast());
    verify(db).seal(any(), any());
  }

  @Test
  void lostFinishReplyReadsCommittedOutcomeThroughRecoveryWithoutAnotherApply() {
    doAnswer(
            i -> {
              finish(i.getArgument(0), i.getArgument(2));
              throw new IllegalStateException("lost commit reply");
            })
        .when(db)
        .finish(any(), any(), any());
    doAnswer(
            i -> {
              Sealed sealed = i.getArgument(1);
              assertThat(sealed.turn().getTickId()).isEqualTo(lastTick);
              assertThat(sealed.id()).isEqualTo(stored.getBatchId());
              assertThat(open).isNull();
              return List.of();
            })
        .when(recovery)
        .finish(any(), any(), any());
    var run = start(REGION);
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.FINISH);
    run.run();
    assertThat(run.phase).isEqualTo(Phase.DUE);
    assertThat(run.turn().getTickId()).isOne();
    verify(calls).apply(any(), any(), eq(false));
    verify(recovery).finish(any(), any(), any());
    verify(db).seal(any(), any());
  }

  @Test
  void shutdownDuringAcquisitionWithdrawsTheLateGrantBeforeInstall() {
    var run = new RegionRun(new Target(REGION, 1, Optional.empty(), 250), services, 0);
    doAnswer(
            i -> {
              run.retire();
              return Optional.of(lease);
            })
        .when(leases)
        .acquire(any(), anyLong(), anyLong());
    run.run();
    assertThat(run.lost()).isTrue();
    verify(lease).retire();
    verify(recovery, never()).install(any(), any(), anyString());
  }

  @Test
  void renewalLossDuringActivationCannotPublishToPlay() {
    var run = new RegionRun(new Target(REGION, 1, Optional.empty(), 250), services, 0);
    run.run();
    assertThat(run.phase).isEqualTo(Phase.HOLDERS);
    when(lease.renew()).thenReturn(false);
    doAnswer(
            i -> {
              run.renew();
              return true;
            })
        .when(recovery)
        .activate(any(), any());
    run.run();
    assertThat(run.lost()).isTrue();
    verify(lease).retire();
    verify(lease, never()).activated(any());
  }

  @Test
  void lossWhileQueuedPreventsEvenThePlanningCall() {
    var run = start(REGION);
    RegionRun.select(List.of(run));
    when(lease.current()).thenReturn(false);
    run.run();
    assertThat(run.lost()).isTrue();
    verify(calls, never()).plan(any(), any());
    verify(db, never()).seal(any(), any());
  }

  private SimpleMeterRegistry meters() {
    var registry = new SimpleMeterRegistry();
    Metrics.addRegistry(registry);
    return registry;
  }

  private static double counted(SimpleMeterRegistry registry, String name, String... tags) {
    var counter = registry.find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }

  private void slowWorld(long millis) {
    doAnswer(
            call -> {
              checkCallLimit(call.getArgument(1));
              time.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
              return plan(call.getArgument(0), false);
            })
        .when(calls)
        .plan(any(), any());
  }

  @Test
  void aSlowAnswerIsUsedAndCountedWithoutARetryOrARefusal() {
    var registry = meters();
    try {
      var run = start(REGION);
      tick(run);
      assertThat(counted(registry, "firemud.regions.slow")).isZero();
      stored = null;
      slowWorld(500);
      time.set(run.due);
      tick(run);
      assertThat(run.turn().getTickId()).isEqualTo(2);
      assertThat(applications).isEqualTo(2);
      assertThat(run.waiting()).isFalse();
      assertThat(counted(registry, "firemud.regions.slow")).isOne();
      // The mock answers check the same deadline bounds at dispatch, before later tick work.
      verify(calls, times(2)).plan(any(), any());
      verify(calls, times(2)).apply(any(), any(), eq(false));
      verify(recovery, never()).reserveRetry(any(), anyString());
    } finally {
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  @Test
  void aRegionOverASecondLateRefusesStepsUntilOneTickIsOnTime() {
    var run = start(REGION);
    slowWorld(500);
    // Each tick falls 250 ms further behind, and every saved step is still applied once.
    for (int tick = 0; tick < 12; tick++) {
      stored = null;
      time.set(Math.max(time.get(), run.due));
      long due = run.due;
      tick(run);
      long late = TimeUnit.NANOSECONDS.toMillis(time.get() - due);
      if (late > 1000) break;
      assertThat(run.waiting()).as("%d ms late", late).isFalse();
    }
    assertThat(run.waiting()).isTrue();
    long applied = run.turn().getTickId();
    assertThat(applications).isEqualTo((int) applied);
    // Late but within a second is not yet on time.
    stored = null;
    time.set(run.due);
    tick(run);
    assertThat(run.waiting()).isTrue();
    count = 0;
    time.set(run.due);
    tick(run);
    assertThat(run.waiting()).isFalse();
    assertThat(run.turn().getTickId()).isEqualTo(applied + 2);
  }

  @Test
  void typingAtTwiceTheCapacityKeepsTheQueueBoundedAndEndsWithoutRefusals() {
    var run = start(REGION);
    var queue = new AtomicLong();
    var largest = new AtomicLong();
    var arrivals = new AtomicLong(2);
    var refused = new AtomicInteger();
    // A tick costs a millisecond for each waiting step, so 250 a tick is the capacity.
    doAnswer(
            call -> {
              List<CommandTurn> due = call.getArgument(0);
              long cost = queue.get();
              for (long ms = 0; ms < cost; ms++) type(run, queue, arrivals.get(), refused);
              largest.accumulateAndGet(queue.get(), Math::max);
              queue.addAndGet(-Math.min(cost, 250));
              return java.util.Map.of(
                  due.getFirst(), PlanMovesRequest.newBuilder().setTurn(due.getFirst()).build());
            })
        .when(db)
        .pickOrAdvance(any(), any());
    long overloaded = TimeUnit.MINUTES.toNanos(5);
    long quiet = overloaded + TimeUnit.MINUTES.toNanos(1);
    int refusedUnderLoad = 0;
    while (time.get() < quiet) {
      if (arrivals.get() == 2 && time.get() >= overloaded) {
        arrivals.set(0);
        refusedUnderLoad = refused.get();
      }
      if (time.get() < run.due) type(run, queue, arrivals.get(), refused);
      else tick(run);
    }
    assertThat(refusedUnderLoad).isPositive();
    assertThat(largest.get()).isLessThan(5_000);
    assertThat(run.turn().getTickId()).isGreaterThan(240 + 60);
    assertThat(queue.get()).isZero();
    assertThat(run.waiting()).isFalse();
  }

  /** One millisecond of typing. A refused step costs nothing and is not queued. */
  private void type(RegionRun run, AtomicLong queue, long arrivals, AtomicInteger refused) {
    time.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
    if (run.waiting()) refused.addAndGet((int) arrivals);
    else queue.addAndGet(arrivals);
  }

  @ParameterizedTest
  @ValueSource(strings = {"55P03", "40P01", "40001", "57014", "pool", "pool 08001"})
  void aTransientSealRollbackRepeatsTheSamePickUnderTheSameOwner(String sqlState) {
    var failed = new AtomicInteger();
    doAnswer(
            call -> {
              if (failed.incrementAndGet() == 1) throw sql(sqlState);
              return Optional.of(open = seal(call.getArgument(1)));
            })
        .when(db)
        .seal(any(), any());
    var run = start(REGION);
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.PLAN);
    assertThat(run.waiting()).isFalse();
    time.set(run.retryAt);
    run.run();
    assertThat(outcome).isEqualTo("applied");
    assertThat(run.lost()).isFalse();
    verify(recovery).install(any(), any(), anyString());
    verify(db).pickOrAdvance(any(), any());
    var picked = ArgumentCaptor.forClass(PlanMovesRequest.class);
    verify(db, times(2)).seal(picked.capture(), any());
    assertThat(picked.getAllValues()).containsOnly(picked.getValue());
  }

  @ParameterizedTest
  @ValueSource(strings = {"23514", "22003", "P0001", "42P01"})
  void aPersistentSealViolationStallsWithoutReplanningOrFinishing(String sqlState) {
    doThrow(sql(sqlState)).when(db).seal(any(), any());
    var run = start(REGION);
    tick(run);
    for (int i = 0; i < 4; i++) {
      time.addAndGet(TimeUnit.SECONDS.toNanos(5));
      run.run();
    }
    verify(recovery).stall(installed, "SEAL SQLSTATE " + sqlState);
    verify(calls).plan(any(), any());
    verify(db).seal(any(), any());
    verify(calls, never()).apply(any(), any(), anyBoolean());
    assertThat(run.lost()).isTrue();
    assertThat(lastTick).isEqualTo(-1);
    assertThat(open).isNull();
    assertThat(outcome).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"08006", "08007", "57P01", "40003"})
  void aSealWithALostReplyIsLeftToTheNextOwner(String sqlState) {
    doThrow(sql(sqlState)).when(db).seal(any(), any());
    var run = start(REGION);
    tick(run);
    assertThat(run.lost()).isTrue();
    verify(db).seal(any(), any());
    verify(calls, never()).apply(any(), any(), anyBoolean());
  }

  private static RuntimeException sql(String state) {
    // Hikari throws this when no connection is free, with the state of its last failure if any.
    if (state.startsWith("pool"))
      return new org.jooq.exception.DataAccessException(
          "forced",
          new java.sql.SQLTransientConnectionException(
              "forced", state.equals("pool") ? null : "08001"));
    return new org.jooq.exception.DataAccessException(
        "forced", new java.sql.SQLException("forced", state));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 200})
  void uncommittedFinishRetriesWithoutAnotherApplyHoweverOftenItFails(int failures) {
    var registry = meters();
    try {
      doThrow(sql("55P03")).when(db).finish(any(), any(), any());
      var left = new AtomicLong(failures - 1L);
      doAnswer(
              i -> {
                if (left.getAndDecrement() > 0) throw sql("XX000");
                return finish(i.getArgument(0), i.getArgument(2));
              })
          .when(recovery)
          .finish(any(), any(), any());
      var run = start(REGION);
      tick(run);
      assertThat(run.phase).isEqualTo(Phase.FINISH);
      assertThat(run.retryAt).isEqualTo(TimeUnit.MILLISECONDS.toNanos(250));
      for (int i = 1; i < failures; i++) {
        time.set(run.retryAt);
        run.run();
        assertThat(run.phase).isEqualTo(Phase.FINISH);
        assertThat(outcome).isNull();
        assertThat(run.retryAt - time.get()).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(5));
        // The alarm rises once for each minute of failures, a retry late at most.
        double reports =
            counted(registry, "firemud.regions.retry", "phase", "FINISH", "event", "stuck");
        assertThat(reports)
            .isBetween(
                Math.floor(TimeUnit.NANOSECONDS.toSeconds(time.get()) / 65.0),
                Math.floor(TimeUnit.NANOSECONDS.toSeconds(time.get()) / 60.0));
      }
      time.set(run.retryAt);
      run.run();
      assertThat(run.phase).isEqualTo(Phase.DUE);
      assertThat(run.turn().getTickId()).isOne();
      assertThat(outcome).isEqualTo("applied");
      verify(calls).apply(any(), any(), anyBoolean());
      verify(db).seal(any(), any());
      verify(recovery, times(failures)).finish(any(), any(), any());
      verify(recovery, never()).stall(any(), anyString());
    } finally {
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {1750, 30000})
  void latePlanUsesTheSamePickAndFreshDeadline(long outageMs) {
    unavailable = Phase.PLAN;
    resumeAt.set(TimeUnit.MILLISECONDS.toNanos(outageMs));
    var run = start(REGION);
    tick(run);
    int failures = retryUntilResponsive(run);
    if (outageMs == 1750) assertThat(failures).isEqualTo(3);
    var planned = ArgumentCaptor.forClass(PlanMovesRequest.class);
    var limits = ArgumentCaptor.forClass(Deadline.class);
    verify(calls, times(failures + 1)).plan(planned.capture(), limits.capture());
    assertThat(planned.getAllValues()).containsOnly(planned.getValue());
    assertThat(limits.getAllValues()).doesNotHaveDuplicates();
    verify(db).pickOrAdvance(any(), any());
    assertRecovered(run);
  }

  @Test
  void settlementResumesWithoutReinstallingAndBeforeServingMoves() {
    unavailable = Phase.SETTLE;
    resumeAt.set(TimeUnit.SECONDS.toNanos(30));
    var run = new RegionRun(new Target(REGION, 1, Optional.empty(), 250), services, 0);
    run.run();
    var order = inOrder(recovery, sessions, calls);
    order.verify(sessions).installing(run.target, installed);
    order.verify(recovery).install(run.target, installed, "correlation");
    order.verify(sessions).installed(run.target, installed);
    order.verify(calls).settle(any(), any());
    verify(lease, never()).activated(any());
    int failures = retryUntilResponsive(run);
    var requests = ArgumentCaptor.forClass(SettleRegionRequest.class);
    verify(calls, times(failures + 1)).settle(requests.capture(), any());
    assertThat(requests.getAllValues()).containsOnly(requests.getValue());
    verify(recovery).install(any(), any(), anyString());
    assertThat(run.phase).isEqualTo(Phase.HOLDERS);
    run.run();
    tick(run);
    assertRecovered(run);
  }

  @Test
  void lostWorldRepliesForThirtySecondsKeepOneDigestOneResultAndOneAlert() {
    unavailable = Phase.APPLY;
    resumeAt.set(TimeUnit.SECONDS.toNanos(30));
    var registry = new SimpleMeterRegistry();
    Metrics.addRegistry(registry);
    try {
      var run = start(REGION);
      tick(run);
      int failures = retryUntilResponsive(run);
      var sent = ArgumentCaptor.forClass(ApplyMoveBatchRequest.class);
      verify(calls, times(failures + 1)).apply(sent.capture(), any(), anyBoolean());
      assertThat(sent.getAllValues()).containsOnly(sent.getValue());
      verify(recovery).finish(any(), any(), any());
      verify(db, never()).finish(any(), any(), any());
      for (String event : List.of("waiting", "recovered")) {
        assertThat(
                registry
                    .get("firemud.regions.retry")
                    .tags("phase", "APPLY", "event", event)
                    .counter()
                    .count())
            .isEqualTo(1.0);
      }
      assertRecovered(run);
    } finally {
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  private int retryUntilResponsive(RegionRun run) {
    int failures = 0;
    while (time.get() < resumeAt.get()) {
      // One or two failures are not an outage yet.
      assertThat(run.waiting()).isEqualTo(failures >= 2);
      assertThat(run.lost()).isFalse();
      assertThat(run.phase).isEqualTo(unavailable);
      assertThat(outcome).isNull();
      long pause = Math.min(5000L, 250L << Math.min(5, failures));
      assertThat(run.retryAt - time.get()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(pause));
      time.set(run.retryAt);
      if (run.phase == Phase.DUE) RegionRun.select(List.of(run));
      else run.run();
      failures++;
    }
    return failures;
  }

  private void assertRecovered(RegionRun run) {
    assertThat(outcome).isEqualTo("applied");
    assertThat(applications).isOne();
    assertThat(open).isNull();
    assertThat(run.phase).isEqualTo(Phase.DUE);
    assertThat(run.turn().getTickId()).isOne();
    assertThat(run.due).isEqualTo(time.get() + TimeUnit.MILLISECONDS.toNanos(250));
    verify(leases).acquire(any(), anyLong(), anyLong());
    verify(db).seal(any(), any());
    verify(recovery, never()).stall(any(), anyString());
    verify(lease, never()).retire();
    // The recovered tick itself was late. The next one on time takes new steps again.
    count = 0;
    time.set(run.due);
    tick(run);
    assertThat(run.waiting()).isFalse();
  }

  @Test
  void idleEligibilityFailureResumesWithOneTickAndNoCatchUpBurst() {
    count = 0;
    unavailable = Phase.DUE;
    resumeAt.set(TimeUnit.SECONDS.toNanos(30));
    var run = start(REGION);
    tick(run);
    retryUntilResponsive(run);
    assertThat(run.turn().getTickId()).isOne();
    assertThat(run.due).isEqualTo(time.get() + TimeUnit.MILLISECONDS.toNanos(250));
    verify(lease, never()).retire();
    verify(calls, never()).plan(any(), any());
  }

  @Test
  void redisReadAndRenewalOutageSuspendsWorkUntilSameGrantIsConfirmed() {
    var run = start(REGION);
    RegionRun.select(List.of(run));
    when(lease.current()).thenThrow(new IllegalStateException("socket")).thenReturn(true);
    when(lease.renew())
        .thenAnswer(i -> {
          if (time.get() < TimeUnit.SECONDS.toNanos(30)) throw new IllegalStateException("timeout");
          return true;
        });
    run.run();
    int failures = 0;
    for (long delay : List.of(250L, 500L, 1000L, 2000L, 4000L, 5000L, 5000L, 5000L, 5000L, 5000L)) {
      assertThat(run.waiting()).isEqualTo(++failures >= 3);
      assertThat(run.lost()).isFalse();
      run.run();
      verify(calls, never()).plan(any(), any());
      time.addAndGet(TimeUnit.MILLISECONDS.toNanos(delay));
      assertThat(run.renewalDue(time.get() - 1)).isFalse();
      assertThat(run.renewalDue(time.get())).isTrue();
      run.renew();
    }
    assertThat(run.waiting()).isFalse();
    run.run();
    assertRecovered(run);
  }

  @Test
  void unprovenRenewalStopsIdleAdvancementAndRetiresAtLastKnownExpiry() {
    var run = start(REGION);
    when(lease.renew()).thenThrow(new IllegalStateException("timeout"));
    run.renew();
    RegionRun.select(List.of(run));
    assertThat(run.lost()).isFalse();
    when(lease.expired()).thenReturn(true);
    RegionRun.select(List.of(run));
    assertThat(run.lost()).isTrue();
    verify(lease).retire();
    verify(db, never()).pickOrAdvance(any(), any());
  }

  @Test
  void contradictoryEvidenceStillStallsImmediately() {
    doThrow(Status.DATA_LOSS.asRuntimeException()).when(calls).plan(any(), any());
    var run = start(REGION);
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.STALL);
    run.run();
    verify(recovery).stall(installed, "PLAN DATA_LOSS");
    verify(db, never()).seal(any(), any());
    verify(lease).retire();
  }

  @Test
  void restartHonorsPersistedPauseThenStopsBeforeSendingAnExpiredBatch() {
    var before = start(REGION);
    loseReply = true;
    tick(before);
    var preserved = open;
    var next =
        new RegionRun(new Target(REGION, 1, Optional.of(installed), 250), services, time.get());
    when(recovery.reserveRetry(any(), eq(preserved.id())))
        .thenReturn(new RegionCommands.Retry(40, 900, false))
        .thenReturn(new RegionCommands.Retry(40, 0, true));
    next.run();
    assertThat(next.phase).isEqualTo(Phase.SETTLE);
    assertThat(next.retryAt).isEqualTo(TimeUnit.MILLISECONDS.toNanos(900));
    time.set(next.retryAt);
    next.run();
    assertThat(next.lost()).isTrue();
    assertThat(open).isSameAs(preserved);
    assertThat(outcome).isNull();
    verify(calls).settle(any(), any()); // Only the initial installation.
    verify(calls).apply(any(), any(), anyBoolean());
    verify(recovery, never()).finish(any(), any(), any());
    verify(lease).retire();
  }

  @Test
  void noReplyToAnAuthorizedSettlementCannotStartAnotherWorldCall() {
    var before = start(REGION);
    loseReply = true;
    tick(before);
    var original = open;
    unavailable = Phase.SETTLE;
    resumeAt.set(TimeUnit.SECONDS.toNanos(30));
    var next =
        new RegionRun(new Target(REGION, 1, Optional.of(installed), 250), services, time.get());
    when(recovery.reserveRetry(any(), eq(original.id())))
        .thenReturn(new RegionCommands.Retry(17_285, 0, false))
        .thenReturn(new RegionCommands.Retry(17_285, 0, true));
    next.run();
    time.set(next.retryAt);
    next.run();
    assertThat(next.lost()).isTrue();
    assertThat(open).isSameAs(original);
    assertThat(outcome).isNull();
    verify(calls, times(2)).settle(any(), any()); // Startup and the authorized recovery.
    verify(calls).apply(any(), any(), anyBoolean());
    verify(recovery, never()).finish(any(), any(), any());
  }

  @Test
  void anExhaustedApplyNeverDispatchesAnotherCopyOrInventsAReply() {
    loseReply = true;
    var run = start(REGION);
    tick(run);
    when(recovery.reserveRetry(installed, open.id()))
        .thenReturn(new RegionCommands.Retry(17_284, 0, true));
    time.set(run.retryAt);
    run.run();
    assertThat(run.lost()).isTrue();
    assertThat(open).isNotNull();
    assertThat(outcome).isNull();
    verify(calls).apply(any(), any(), anyBoolean());
    verify(db, never()).finish(any(), any(), any());
    verify(recovery, never()).finish(any(), any(), any());
  }

  @Test
  void maximumSendCountMatchesOneDayOfBackoff() {
    long elapsed = 0;
    for (int attempts = 1; attempts < 17_284; attempts++)
      elapsed += RegionBackoff.delayMs(attempts);
    assertThat(elapsed).isLessThan(TimeUnit.DAYS.toMillis(1));
    assertThat(elapsed + RegionBackoff.delayMs(17_284)).isGreaterThan(TimeUnit.DAYS.toMillis(1));
  }

  @Test
  void expiredLeasePreventsRetryAndClaimLosingLeaseBeforeRevalidationCannotSettle() {
    loseReply = true;
    var run = start(REGION);
    tick(run);
    when(lease.current()).thenReturn(false);
    run.run();
    assertThat(run.lost()).isTrue();
    verify(calls).apply(any(), any(), anyBoolean());
    assertThat(start(REGION).lost()).isTrue();
    verify(calls).settle(any(), any());
  }

  @Test
  void retryInstallationAfterLostCommitUsesExactFenceAndCorrelation() {
    var attempts = new java.util.ArrayList<RegionOwner>();
    doAnswer(
            i -> {
              attempts.add(i.getArgument(1));
              if (attempts.size() == 1) throw new IllegalStateException();
              return new Installed(-1, Optional.empty());
            })
        .when(recovery)
        .install(any(), any(), eq("correlation"));
    var run = start(REGION);
    assertThat(run.phase).isEqualTo(Phase.HOLDERS);
    assertThat(attempts).hasSize(2);
    assertThat(attempts.getFirst()).isEqualTo(attempts.getLast());
    verify(leases).acquire(any(), anyLong(), anyLong());
  }

  @Test
  void anUnansweredHolderCannotDelayAnEpochChangeAfterSettlement() {
    start(REGION);
    var old = installed;
    var recovering =
        new RegionRun(new Target(REGION, 1, Optional.of(old), 250), services, time.get());
    recovering.run();
    assertThat(recovering.phase).isEqualTo(Phase.HOLDERS);
    var holder =
        new Address(
            REGION,
            "connection",
            CommandHolder.newBuilder()
                .setSessionId(NORTH.getPlayer().getSessionId())
                .setBindingGeneration("1")
                .setFrontEndGeneration(3)
                .build());
    when(recovery.waiting(installed)).thenReturn(List.of(holder));
    when(sessions.probe(holder)).thenReturn(HolderEvidence.NO_REPLY);
    doAnswer(i -> List.of(new Target(REGION, 2, Optional.of(installed), 250)))
        .when(recovery)
        .targets();
    recovering.run();
    assertThat(recovering.lost()).isTrue();
    verify(recovery, never()).activate(eq(installed), any());
    verify(lease, never()).activated(installed);
  }

  @Test
  void holdForFiftySecondsFromFirstQueryAndNeverTreatLocalMissAsDisconnect() {
    var holder =
        new Address(
            REGION,
            "connection",
            CommandHolder.newBuilder()
                .setSessionId(NORTH.getPlayer().getSessionId())
                .setBindingGeneration("1")
                .setFrontEndGeneration(3)
                .build());
    when(recovery.waiting(any())).thenReturn(List.of(holder));
    when(sessions.probe(holder)).thenReturn(HolderEvidence.NOT_SERVED, HolderEvidence.NO_REPLY);
    var run = start(REGION);
    time.set(TimeUnit.SECONDS.toNanos(49));
    run.run();
    verify(recovery, never()).activate(any(), any());
    verify(lease, never()).activated(any());
    time.set(TimeUnit.SECONDS.toNanos(50));
    run.run();
    verify(recovery).activate(installed, java.util.Map.of(holder, Disposition.KEEP));
    verify(lease).activated(installed);
    assertThat(run.phase).isEqualTo(Phase.DUE);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void repeatOnlyTheUnansweredParticipantAndFinishOnce(boolean entitySilent) {
    var run = start(REGION);
    var turn = run.turn();
    var pick =
        PlanMovesRequest.newBuilder()
            .setTurn(turn)
            .addMoves(NORTH)
            .addMoves(RegionCommandExamples.GET_LAMP)
            .build();
    var plan =
        PlanMovesResponse.newBuilder()
            .setTurn(turn)
            .addPlans(ROUTE)
            .addPlans(RegionCommandExamples.PICKUP)
            .build();
    var moves = RegionCommandExamples.BATCH.toBuilder().setTurn(turn);
    moves.setDigest(MoveBatchContract.digest(moves.build()));
    var items = RegionCommandExamples.ITEMS.toBuilder().setTurn(turn);
    items.setDigest(ItemBatchContract.digest(items.build()));
    var itemAnswers =
        RegionCommandExamples.PICKED_UP.toBuilder().setDigest(items.getDigest()).build();
    var batch =
        new Sealed(
            moves.getBatchId(),
            turn,
            plan.getPlansList(),
            Optional.of(moves.build()),
            Optional.of(items.build()));
    org.mockito.Mockito.doReturn(java.util.Map.of(turn, pick)).when(db).pickOrAdvance(any(), any());
    org.mockito.Mockito.doReturn(plan).when(calls).plan(any(), any());
    org.mockito.Mockito.doReturn(Optional.of(batch)).when(db).seal(any(), any());
    open = batch;
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var both = new java.util.concurrent.CountDownLatch(2);
    when(calls.applyItems(any(), any(), anyBoolean()))
        .thenAnswer(i -> {
          both.countDown();
          assertThat(both.await(3, TimeUnit.SECONDS)).isTrue();
          if (entitySilent && attempts.getAndIncrement() == 0)
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          return ApplyItemBatchResponse.newBuilder().setStored(itemAnswers).build();
        });
    doAnswer(
            i -> {
              both.countDown();
              assertThat(both.await(3, TimeUnit.SECONDS)).isTrue();
              if (!entitySilent && attempts.getAndIncrement() == 0)
                throw Status.UNAVAILABLE.asRuntimeException();
              return ApplyMoveBatchResponse.newBuilder()
                  .setStored(answers(moves.build(), false))
                  .build();
            })
        .when(calls)
        .apply(any(), any(), anyBoolean());
    tick(run);
    assertThat(run.phase).isEqualTo(Phase.APPLY);
    verify(db, never()).finishItems(any(), any(), any(), any());
    time.set(run.retryAt);
    run.run();
    verify(calls, times(entitySilent ? 2 : 1)).applyItems(any(), any(), anyBoolean());
    verify(calls, times(entitySilent ? 1 : 2)).apply(any(), any(), anyBoolean());
    verify(recovery).reserveRetry(any(), eq(batch.id()));
    verify(recovery).finishItems(any(), eq(batch), any(), eq(itemAnswers));
    assertThat(run.phase).isEqualTo(Phase.DUE);
  }

  @Test
  void failedEmptyItemSettlementDoesNotHoldMovement() {
    var run = start(REGION);
    verify(calls, never()).settleItems(any(), any());
    when(calls.settleItems(any(), any()))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException())
        .thenReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder()
                .setInstalledWithoutItems(Empty.getDefaultInstance())
                .build());
    run.installEntity();
    verify(recovery, never()).entityReady(any());
    tick(run);
    assertThat(outcome).isEqualTo("applied");
    time.addAndGet(TimeUnit.SECONDS.toNanos(2));
    assertThat(run.needsEntity(time.get())).isTrue();
    run.installEntity();
    verify(recovery).entityReady(any());
    assertThat(run.needsEntity(time.get())).isFalse();
  }

  @Test
  void itemsWithdrawnWhileReadinessIsStillBeingReportedAreInstalledAgain() {
    var run = start(REGION);
    when(calls.settleItems(any(), any()))
        .thenReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder()
                .setInstalledWithoutItems(Empty.getDefaultInstance())
                .build());
    doAnswer(
            call -> {
              // The stored readiness is visible: a whole tick finds Entity gone before we return.
              var pick =
                  PlanMovesRequest.newBuilder()
                      .setTurn(run.turn())
                      .addMoves(RegionCommandExamples.GET_LAMP)
                      .build();
              org.mockito.Mockito.doReturn(java.util.Map.of(run.turn(), pick))
                  .when(db)
                  .pickOrAdvance(any(), any());
              org.mockito.Mockito.doReturn(
                      PlanMovesResponse.newBuilder()
                          .setTurn(run.turn())
                          .addPlans(
                              MovePlan.newBuilder()
                                  .setMove(RegionCommandExamples.GET_LAMP)
                                  .setCost(1)
                                  .setPresentation(RegionalLine.newBuilder().setKind("GET"))
                                  .setRefusalReason("ITEM_UNAVAILABLE"))
                          .build())
                  .when(calls)
                  .plan(any(), any());
              org.mockito.Mockito.doReturn(Optional.empty()).when(db).seal(any(), any());
              tick(run);
              verify(db).seal(any(), any());
              return null;
            })
        .doNothing()
        .when(recovery)
        .entityReady(any());
    run.installEntity();
    time.addAndGet(TimeUnit.SECONDS.toNanos(2));
    assertThat(run.needsEntity(time.get())).isTrue();
    // Entity is still silent, so its earlier answer must not make items ready again.
    org.mockito.Mockito.doThrow(Status.UNAVAILABLE.asRuntimeException())
        .doReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder()
                .setInstalledWithoutItems(Empty.getDefaultInstance())
                .build())
        .when(calls)
        .settleItems(any(), any());
    run.installEntity();
    verify(recovery).entityReady(any());
    time.addAndGet(TimeUnit.SECONDS.toNanos(2));
    assertThat(run.needsEntity(time.get())).isTrue();
    run.installEntity();
    verify(recovery, times(2)).entityReady(any());
    assertThat(run.needsEntity(time.get())).isFalse();
  }

  @Test
  void aTakeoverRepeatsTheSettlementOfItsOpenItemsToCheckEntity() {
    var turn = start(REGION).turn();
    var items = RegionCommandExamples.ITEMS.toBuilder().setTurn(turn);
    items.getMembersBuilder(0).setOrdinal(0);
    items.setDigest(ItemBatchContract.digest(items.build()));
    var answers = RegionCommandExamples.PICKED_UP.toBuilder().setDigest(items.getDigest());
    answers.getAnswersBuilder(0).setOrdinal(0);
    open =
        new Sealed(
            items.getBatchId(),
            turn,
            List.of(RegionCommandExamples.PICKUP),
            Optional.empty(),
            Optional.of(items.build()));
    org.mockito.Mockito.doReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder().setSettled(answers).build())
        .when(calls)
        .settleItems(any(), any());
    var successor = start(REGION);
    assertThat(successor.phase).isEqualTo(Phase.DUE);
    successor.installEntity();
    var requests =
        org.mockito.ArgumentCaptor.forClass(
            net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest.class);
    verify(calls, times(2)).settleItems(requests.capture(), any());
    assertThat(requests.getAllValues().getFirst().getOpenBatch()).isEqualTo(items.build());
    assertThat(requests.getAllValues().getLast()).isEqualTo(requests.getAllValues().getFirst());
    verify(recovery).entityReady(installed);
  }

  @Test
  void anUnansweredReadinessReportIsRepeated() {
    var run = start(REGION);
    when(calls.settleItems(any(), any()))
        .thenReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder()
                .setInstalledWithoutItems(Empty.getDefaultInstance())
                .build());
    org.mockito.Mockito.doThrow(new IllegalStateException("no answer"))
        .doNothing()
        .when(recovery)
        .entityReady(any());
    run.installEntity();
    time.addAndGet(TimeUnit.SECONDS.toNanos(2));
    assertThat(run.needsEntity(time.get())).isTrue();
    run.installEntity();
    assertThat(run.needsEntity(time.get())).isFalse();
  }
}
