package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.REGION;
import static net.firedevops.firemud.common.command.RegionCommandExamples.SEVEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.Empty;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Installed;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.gamesession.service.impl.TickScheduler;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

class RegionSchedulerTest {
  private final RegionCommands db = mock(RegionCommands.class);
  private final RegionCommands.Recovery recovery = mock(RegionCommands.Recovery.class);
  private final RegionSessions sessions = mock(RegionSessions.class);
  private final RegionLeases leases = mock(RegionLeases.class);
  private final RegionLeases.Lease lease = mock(RegionLeases.Lease.class);
  private final RegionCalls calls = mock(RegionCalls.class);
  private final AtomicLong time = new AtomicLong();

  private RegionScheduler clock(int interval) {
    var settings = new RegionSettings(interval, 5000, 300, 3, 1, 3, 3, 3, 50, 20, 2);
    return new RegionScheduler(
        new RegionRun.Services(db, recovery, leases, sessions, calls, settings, time::get));
  }

  RegionSchedulerTest() {
    when(lease.correlation()).thenReturn("correlation");
    when(lease.current()).thenReturn(true);
    when(leases.acquire(any(), anyLong(), anyLong())).thenReturn(Optional.of(lease));
    when(recovery.install(any(), any(), anyString()))
        .thenReturn(new Installed(-1, Optional.empty()));
    when(recovery.activate(any(), any())).thenReturn(true);
    when(calls.settle(any(), any()))
        .thenReturn(
            SettleRegionResponse.newBuilder()
                .setInstalledWithoutMoves(Empty.getDefaultInstance())
                .build());
  }

  private static Target target(CommandRegion region, int cadence) {
    return new Target(region, 1, Optional.empty(), cadence);
  }

  private static void pulseUntil(RegionScheduler scheduler, BooleanSupplier done)
      throws InterruptedException {
    long start = System.nanoTime();
    while (!done.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
      scheduler.pulse();
      Thread.sleep(2);
    }
    assertThat(done.getAsBoolean()).isTrue();
  }

  @Test
  void transferDuringStartupQueuesOneFreshScanAndUsesNormalRecovery() throws Exception {
    var reading = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var second = new CountDownLatch(1);
    var serving = new CountDownLatch(1);
    when(recovery.targets())
        .thenAnswer(i -> {
          if (reading.getCount() > 0) {
            reading.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of();
          }
          second.countDown();
          return List.of(target(REGION, 250));
        });
    doAnswer(
            i -> {
              serving.countDown();
              return null;
            })
        .when(lease)
        .activated(any());
    try (var scheduler = clock(250)) {
      var discoveryField = RegionScheduler.class.getDeclaredField("discovery");
      discoveryField.setAccessible(true);
      var discovery = (ScheduledExecutorService) discoveryField.get(scheduler);
      Future<?> countChecked;
      scheduler.start();
      try {
        assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 100; i++) scheduler.requestDiscovery(REGION, 1);
        verify(leases, never()).acquire(any(), anyLong(), anyLong());
        // The first scan is still held. Queue the count check after every requested
        // follow-up and before the periodic scan can be rescheduled.
        countChecked = discovery.submit(() -> verify(recovery, times(2)).targets());
      } finally {
        release.countDown();
      }
      assertThat(second.await(750, TimeUnit.MILLISECONDS)).isTrue();
      countChecked.get(5, TimeUnit.SECONDS);
      assertThat(serving.await(5, TimeUnit.SECONDS)).isTrue();
      var order = inOrder(leases, recovery, calls, lease);
      order.verify(leases).acquire(REGION, 1, 300);
      order.verify(recovery).install(any(), any(), anyString());
      order.verify(calls).settle(any(), any());
      order.verify(recovery).activate(any(), any());
      order.verify(lease).activated(any());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {100, 250})
  void dueClockSurvivesSkippedLockAndNeverSkipsAnImmediateTick(int cadence) throws Exception {
    var ticks = new java.util.concurrent.CopyOnWriteArrayList<Long>();
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          List<CommandTurn> due = i.getArgument(0);
          var turn = due.getFirst();
          ticks.add(turn.getTickId());
          if (ticks.size() == 1) return java.util.Map.of();
          return java.util.Map.of(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
        });
    when(lease.renew()).thenReturn(true);
    try (var scheduler = clock(cadence)) {
      scheduler.reconcile(List.of(target(REGION, cadence)));
      pulseUntil(scheduler, () -> !ticks.isEmpty() && !scheduler.selecting());
      pulseUntil(
          scheduler,
          () -> {
            if (ticks.size() >= 2) return true;
            time.updateAndGet(t ->
                Math.min(t + TimeUnit.MILLISECONDS.toNanos(4), TimeUnit.MILLISECONDS.toNanos(90)));
            return false;
          });
      pulseUntil(scheduler, () -> !scheduler.selecting());
      time.set(TimeUnit.MILLISECONDS.toNanos(cadence - 1));
      scheduler.pulse();
      assertThat(ticks).containsExactly(0L, 0L);
      time.set(TimeUnit.MILLISECONDS.toNanos(cadence * 2L));
      pulseUntil(scheduler, () -> ticks.size() >= 4);
      assertThat(ticks).containsExactly(0L, 0L, 1L, 2L);
    }
  }

  @Test
  void skippedLockCannotDispatchTwiceDuringTheSamePulseOrWhileBusy() throws Exception {
    var callsStarted = new AtomicInteger();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          callsStarted.incrementAndGet();
          entered.countDown();
          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
          return java.util.Map.of();
        });
    try (var scheduler = clock(250)) {
      scheduler.reconcile(List.of(target(REGION, 250)));
      pulseUntil(scheduler, () -> entered.getCount() == 0);
      try {
        for (int i = 0; i < 50; i++) scheduler.pulse();
        assertThat(callsStarted.get()).isOne();
      } finally {
        release.countDown();
      }
      // Only a later pulse can admit the skipped turn for its isolated retry.
      when(lease.renew()).thenReturn(true);
      pulseUntil(
          scheduler,
          () -> {
            if (callsStarted.get() >= 2) return true;
            time.addAndGet(TimeUnit.MILLISECONDS.toNanos(4));
            return false;
          });
      assertThat(callsStarted.get()).isEqualTo(2);
    }
  }

  @Test
  void groupedAndIsolatedSelectionAlternateWhenOnlyOneWorkerRemains() throws Exception {
    var group = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var retryA = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var retryB = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var blocker = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var seeded = java.util.concurrent.ConcurrentHashMap.<CommandRegion>newKeySet();
    var admissions = new java.util.concurrent.CopyOnWriteArrayList<CommandRegion>();
    var contending = new java.util.concurrent.atomic.AtomicBoolean();
    var blockerEntered = new CountDownLatch(1);
    var blockerRelease = new CountDownLatch(1);
    var firstRelease = new CountDownLatch(1);
    var secondRelease = new CountDownLatch(1);
    when(lease.renew()).thenReturn(true);
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          List<CommandTurn> turns = i.getArgument(0);
          var picks = new HashMap<CommandTurn, PlanMovesRequest>();
          if (turns.stream().anyMatch(t -> t.getOwner().getRegion().equals(blocker))) {
            assertThat(turns).hasSize(1);
            blockerEntered.countDown();
            assertThat(blockerRelease.await(5, TimeUnit.SECONDS)).isTrue();
            for (var turn : turns) {
              picks.put(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
            }
            return picks;
          }
          if (!contending.get()) {
            for (var turn : turns) {
              var region = turn.getOwner().getRegion();
              seeded.add(region);
              if (region.equals(group)) {
                picks.put(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
              }
            }
            return picks;
          }
          assertThat(turns).hasSize(1);
          var turn = turns.getFirst();
          var region = turn.getOwner().getRegion();
          admissions.add(region);
          if (admissions.size() == 1) {
            assertThat(firstRelease.await(5, TimeUnit.SECONDS)).isTrue();
          } else if (admissions.size() == 2) {
            assertThat(secondRelease.await(5, TimeUnit.SECONDS)).isTrue();
          }
          // Grouped work advances a tick. Isolated work remains eligible for retry.
          if (region.equals(group)) {
            picks.put(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
          }
          return picks;
        });
    try (var scheduler = clock(250)) {
      try {
        var initial = List.of(target(group, 250), target(retryA, 250), target(retryB, 250));
        scheduler.reconcile(initial);
        // Complete the initial selection so both retries are isolated and the group
        // is due at the next tick. Do not advance fake time until all three settle.
        pulseUntil(scheduler, () -> seeded.size() == 3 && !scheduler.selecting());
        scheduler.reconcile(
            List.of(
                target(group, 250),
                target(retryA, 250),
                target(retryB, 250),
                target(blocker, 250)));
        pulseUntil(scheduler, () -> blockerEntered.getCount() == 0);

        contending.set(true);
        time.set(TimeUnit.MILLISECONDS.toNanos(250));
        pulseUntil(scheduler, () -> admissions.size() == 1);
        assertThat(admissions).containsExactly(group);
        for (int i = 0; i < 20; i++) scheduler.pulse();
        assertThat(admissions).hasSize(1);

        // Advance the clock before the group completes so it is still due
        // when the other worker becomes available; the retries are due too.
        time.set(TimeUnit.MILLISECONDS.toNanos(500));
        firstRelease.countDown();
        pulseUntil(scheduler, () -> admissions.size() == 2);
        assertThat(admissions.get(1)).isIn(retryA, retryB);
        for (int i = 0; i < 20; i++) scheduler.pulse();
        assertThat(admissions).hasSize(2);

        // The other isolated retry is due, so grouped work must get its turn.
        secondRelease.countDown();
        pulseUntil(scheduler, () -> admissions.size() >= 3);
        assertThat(admissions.get(2)).isEqualTo(group);
      } finally {
        firstRelease.countDown();
        secondRelease.countDown();
        blockerRelease.countDown();
      }
    }
  }

  @Test
  void anOwnerWhoseSuccessorDiedMakesWayForANewInstallation() throws Exception {
    var installed = new java.util.concurrent.CopyOnWriteArrayList<RegionOwner>();
    when(recovery.install(any(), any(), anyString()))
        .thenAnswer(i -> {
          installed.add(i.getArgument(1));
          return new Installed(-1, Optional.empty());
        });
    var serving = new java.util.concurrent.CopyOnWriteArrayList<RegionOwner>();
    when(recovery.targets())
        .thenAnswer(i -> List.of(new Target(REGION, 1, Optional.of(installed.getLast()), 250)));
    doAnswer(i -> serving.add(i.getArgument(0))).when(lease).activated(any());
    try (var scheduler = clock(250)) {
      scheduler.reconcile(List.of(target(REGION, 250)));
      pulseUntil(scheduler, () -> serving.size() == 1);
      var first = serving.getFirst();
      scheduler.reconcile(List.of(new Target(REGION, 1, Optional.of(first), 250)));
      verify(lease, never()).retire();
      // Its lease is still good, but a successor closed the region and was never heard of again.
      var closing = List.of(new Target(REGION, 1, Optional.of(first), 250, true, false));
      pulseUntil(
          scheduler,
          () -> {
            scheduler.reconcile(closing);
            return installed.size() == 2;
          });
      verify(lease).retire();
      assertThat(installed.getLast().getOwnerCount()).isEqualTo(2);
      // The successor sees the same region until its own installation commits, and carries on.
      scheduler.reconcile(closing);
      pulseUntil(scheduler, () -> serving.size() == 2);
      assertThat(serving).isEqualTo(installed);
      verify(lease).retire();
    }
  }

  @Test
  void waitingOnlyAfterRepeatedFailuresOfTheAffectedRegion() throws Exception {
    var other = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var attempts = new AtomicInteger();
    when(lease.renew()).thenReturn(true);
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          if (attempts.incrementAndGet() <= 3) throw new IllegalStateException("connection");
          List<CommandTurn> turns = i.getArgument(0);
          var turn = turns.getFirst();
          return java.util.Map.of(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
        });
    try (var scheduler = clock(250)) {
      scheduler.reconcile(List.of(target(REGION, 250)));
      // The mock counts entry. Keep time fixed until the worker has recorded the deadline.
      pulseUntil(scheduler, () -> attempts.get() == 1 && !scheduler.selecting());
      time.set(TimeUnit.MILLISECONDS.toNanos(249));
      scheduler.pulse();
      assertThat(scheduler.selecting()).isFalse();
      assertThat(attempts.get()).isOne();
      assertThat(scheduler.waiting(REGION)).isFalse();
      time.set(TimeUnit.MILLISECONDS.toNanos(250));
      pulseUntil(scheduler, () -> attempts.get() == 2 && !scheduler.selecting());
      time.set(TimeUnit.MILLISECONDS.toNanos(750));
      pulseUntil(scheduler, () -> scheduler.waiting(REGION) && !scheduler.selecting());
      assertThat(attempts.get()).isEqualTo(3);
      assertThat(scheduler.waiting(other)).isFalse();
      // The first good tick is late, so the one after it opens the region again.
      time.set(TimeUnit.MILLISECONDS.toNanos(1750));
      pulseUntil(scheduler, () -> attempts.get() == 4 && !scheduler.selecting());
      assertThat(scheduler.waiting(REGION)).isTrue();
      time.set(TimeUnit.MILLISECONDS.toNanos(2000));
      pulseUntil(scheduler, () -> !scheduler.waiting(REGION) && !scheduler.selecting());
      assertThat(attempts.get()).isEqualTo(5);
    }
  }

  @Test
  void blockedWorldCannotUseAnotherWorldSlotOrBlockParallelRenewals() throws Exception {
    var other = REGION.toBuilder().setGameInstanceId(UUID.randomUUID().toString()).build();
    var same = REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build();
    var occupied = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var renewals = new CountDownLatch(2);
    var healthy = new AtomicInteger();
    var blocked = new AtomicInteger();
    when(lease.renew())
        .thenAnswer(i -> {
          renewals.countDown();
          return renewals.await(5, TimeUnit.SECONDS);
        });
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          List<CommandTurn> due = i.getArgument(0);
          var result = new HashMap<CommandTurn, PlanMovesRequest>();
          for (var turn : due) {
            var pick = PlanMovesRequest.newBuilder().setTurn(turn);
            if (turn.getOwner().getRegion().equals(other)) healthy.incrementAndGet();
            else pick.addMoves(NORTH);
            result.put(turn, pick.build());
          }
          return result;
        });
    when(calls.plan(any(), any()))
        .thenAnswer(i -> {
          blocked.incrementAndGet();
          occupied.countDown();
          assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
          throw new IllegalStateException("unavailable");
        });
    try (var scheduler = clock(100)) {
      scheduler.reconcile(List.of(target(REGION, 100), target(same, 100), target(other, 100)));
      pulseUntil(scheduler, () -> occupied.getCount() == 0 && healthy.get() == 1);
      time.set(TimeUnit.MILLISECONDS.toNanos(100));
      pulseUntil(scheduler, () -> renewals.getCount() == 0 && healthy.get() >= 2);
      assertThat(blocked.get()).isOne();
    } finally {
      release.countDown();
    }
  }

  @Test
  void aSlowWorldLeavesItemWorkersForOthersAndTakesItsOwnRegionsInTurn() throws Exception {
    var slow = new ArrayList<Target>();
    for (int i = 0; i < 20; i++)
      slow.add(
          target(REGION.toBuilder().setRegionId(UUID.randomUUID().toString()).build(), 60_000));
    var healthy = REGION.toBuilder().setGameInstanceId(UUID.randomUUID().toString()).build();
    var asked = new CopyOnWriteArrayList<String>();
    var release = new Semaphore(0);
    var ready = new CountDownLatch(1);
    var idle = ConcurrentHashMap.<CommandRegion>newKeySet();
    when(lease.renew()).thenReturn(true);
    when(db.pickOrAdvance(any(), any()))
        .thenAnswer(i -> {
          List<CommandTurn> due = i.getArgument(0);
          var result = new HashMap<CommandTurn, PlanMovesRequest>();
          for (var turn : due) {
            result.put(turn, PlanMovesRequest.newBuilder().setTurn(turn).build());
            idle.add(turn.getOwner().getRegion());
          }
          return result;
        });
    when(calls.settleItems(any(), any()))
        .thenAnswer(i -> {
          RegionItemsServiceSettleRegionRequest request = i.getArgument(0);
          var region = request.getInstalling().getRegion();
          if (!region.equals(healthy)) {
            asked.add(region.getRegionId());
            assertThat(release.tryAcquire(10, TimeUnit.SECONDS)).isTrue();
            throw new IllegalStateException("unavailable");
          }
          return RegionItemsServiceSettleRegionResponse.newBuilder()
              .setInstalledWithoutItems(Empty.getDefaultInstance())
              .build();
        });
    doAnswer(
            i -> {
              ready.countDown();
              return null;
            })
        .when(recovery)
        .entityReady(any());
    try (var scheduler = clock(60_000)) {
      scheduler.reconcile(slow);
      pulseUntil(scheduler, () -> !asked.isEmpty());
      var all = new ArrayList<>(slow);
      all.add(target(healthy, 60_000));
      scheduler.reconcile(all);
      pulseUntil(scheduler, () -> ready.getCount() == 0);
      // Every other slow region is still waiting. This world has one worker of its own.
      assertThat(asked).hasSize(1);
      // Until its next tick, every region now waits only for its items.
      pulseUntil(scheduler, () -> idle.size() == all.size() && !scheduler.selecting());
      // Each failure is due again at once, yet every region gets a turn before any second try.
      for (int turn = 1; turn < slow.size(); turn++) {
        int before = turn;
        time.addAndGet(TimeUnit.SECONDS.toNanos(2));
        release.release();
        pulseUntil(scheduler, () -> asked.size() > before);
      }
      assertThat(asked).hasSize(slow.size()).doesNotHaveDuplicates();
    } finally {
      release.release(100);
    }
  }

  @Test
  void noticeAndDrainedGenerationSurviveRestartUntilAcknowledged() {
    var address =
        new Address(
            REGION,
            "holder",
            CommandHolder.newBuilder()
                .setSessionId(NORTH.getPlayer().getSessionId())
                .setBindingGeneration("4")
                .setFrontEndGeneration(3)
                .build());
    var notice =
        new Notice(
            "notice",
            RecipientKind.CONNECTION,
            "holder",
            List.of(
                new Result(
                    Optional.of(address),
                    NORTH.getCommandId(),
                    State.REFUSED,
                    Optional.of(2L),
                    "WALL",
                    Optional.empty(),
                    Optional.empty())));
    when(recovery.pending(anyInt())).thenReturn(List.of(notice));
    when(sessions.deliver(notice)).thenReturn(false, true);
    when(recovery.drained()).thenReturn(List.of(address));
    doThrow(new IllegalStateException()).doNothing().when(sessions).teardown(address);
    try (var scheduler = clock(250)) {
      scheduler.sessionEnded(address, EndReason.ENDED_BY_ACCOUNT);
      var order = inOrder(sessions, recovery);
      order.verify(sessions).stopOutput(address);
      order.verify(recovery).end(address, EndReason.ENDED_BY_ACCOUNT);
      scheduler.deliver();
      drainAndWait(scheduler);
      verify(recovery, never()).acknowledgeNotices(any());
      verify(recovery, never()).acknowledgeTeardown(any());
    }
    try (var restarted = clock(250)) {
      restarted.deliver();
      drainAndWait(restarted);
      verify(recovery).acknowledgeNotices(List.of("notice"));
      verify(recovery).acknowledgeTeardown(address);
    }
  }

  private static Address generation(long generation) {
    return new Address(
        REGION,
        "front",
        CommandHolder.newBuilder()
            .setSessionId(NORTH.getPlayer().getSessionId())
            .setBindingGeneration("1")
            .setFrontEndGeneration(generation)
            .build());
  }

  private static void drainAndWait(RegionScheduler scheduler) {
    scheduler.drain();
    awaitTeardowns(scheduler);
  }

  private static void awaitTeardowns(RegionScheduler scheduler) {
    org.awaitility.Awaitility.await()
        .pollInterval(1, TimeUnit.MILLISECONDS)
        .atMost(5, TimeUnit.SECONDS)
        .until(() -> !scheduler.draining());
  }

  @Test
  void nextScanTakesNewWorkBeforeRetryWhileThreeAcknowledgementsWait() throws Exception {
    var retry = generation(1);
    var first = generation(2);
    var second = generation(3);
    var third = generation(4);
    var waiting = List.of(first, second, third);
    var healthy = generation(5);
    var entered = new CountDownLatch(3);
    var answered = new CountDownLatch(1);
    var returned = new AtomicInteger();
    when(recovery.drained())
        .thenReturn(List.of(retry))
        .thenReturn(List.of(retry, first, second, third))
        .thenReturn(List.of(retry, first, second, third, healthy));
    doThrow(new IllegalStateException()).doNothing().when(sessions).teardown(retry);
    doAnswer(
            call -> {
              Address address = call.getArgument(0);
              if (waiting.contains(address)) {
                entered.countDown();
                if (answered.await(5, TimeUnit.SECONDS)) returned.incrementAndGet();
              } else if (address.equals(healthy)) {
                answered.countDown();
              }
              return null;
            })
        .when(recovery)
        .acknowledgeTeardown(any());
    try (var scheduler = clock(250)) {
      drainAndWait(scheduler);
      scheduler.drain();
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      time.set(TimeUnit.SECONDS.toNanos(1));
      drainAndWait(scheduler);
      assertThat(returned.get()).isEqualTo(3);
      for (var address : waiting) {
        verify(sessions).teardown(address);
        verify(recovery).acknowledgeTeardown(address);
      }
      var order = inOrder(recovery);
      order.verify(recovery).acknowledgeTeardown(healthy);
      order.verify(recovery).acknowledgeTeardown(retry);
    }
  }

  @Test
  void aScanCannotRequeueAConfirmedGenerationFromItsOlderSnapshot() {
    var address = generation(1);
    var snapshot = new CountDownLatch(1);
    var confirmations = new AtomicInteger();
    doAnswer(
            call -> {
              if (snapshot.await(5, TimeUnit.SECONDS)) confirmations.incrementAndGet();
              return null;
            })
        .when(recovery)
        .acknowledgeTeardown(address);
    try (var scheduler = clock(250)) {
      when(recovery.drained())
          .thenReturn(List.of(address))
          .thenAnswer(call -> {
            snapshot.countDown();
            awaitTeardowns(scheduler);
            return List.of(address);
          });
      scheduler.drain();
      drainAndWait(scheduler);
      assertThat(confirmations.get()).isOne();
      verify(sessions).teardown(address);
    }
  }

  @Test
  void teardownBacksOffOnlyTheFailedGenerationAndResetsAfterConfirmation() {
    var failed = generation(3);
    var healthy = generation(4);
    var attempts = new ArrayList<Long>();
    when(recovery.drained())
        .thenAnswer(call ->
            time.get() == TimeUnit.SECONDS.toNanos(2) ? List.of(failed, healthy) : List.of(failed));
    doAnswer(
            call -> {
              long second = TimeUnit.NANOSECONDS.toSeconds(time.get());
              attempts.add(second);
              if (second < 17 || second == 18) throw new IllegalStateException();
              return null;
            })
        .when(sessions)
        .teardown(failed);
    try (var scheduler = clock(250)) {
      for (int second = 0; second <= 19; second++) {
        time.set(TimeUnit.SECONDS.toNanos(second));
        drainAndWait(scheduler);
        if (second == 2) verify(recovery).acknowledgeTeardown(healthy);
      }
      assertThat(attempts).containsExactly(0L, 1L, 3L, 7L, 12L, 17L, 18L, 19L);
      verify(recovery, times(2)).acknowledgeTeardown(failed);
    }
  }

  @Test
  void concurrentFailuresShareWarningsUntilAllTeardownsAreConfirmed() {
    var first = generation(3);
    var second = generation(4);
    when(recovery.drained()).thenReturn(List.of(first, second));
    doThrow(new IllegalStateException()).when(sessions).teardown(second);
    doThrow(new IllegalStateException()).when(recovery).acknowledgeTeardown(first);
    var logger = (Logger) LoggerFactory.getLogger(RegionScheduler.class);
    var log = new ListAppender<ILoggingEvent>();
    log.start();
    logger.addAppender(log);
    try (var scheduler = clock(250)) {
      for (int secondOfRun : List.of(0, 1, 2, 3, 7, 25, 29)) {
        time.set(TimeUnit.SECONDS.toNanos(secondOfRun));
        drainAndWait(scheduler);
      }
      verify(recovery, times(5)).acknowledgeTeardown(first);
      verify(sessions, times(5)).teardown(second);
      assertThat(log.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .containsExactly("Will retry session teardown");

      // Another server finished the second. The first still needs an acknowledgement.
      when(recovery.drained()).thenReturn(List.of(first));
      time.set(TimeUnit.SECONDS.toNanos(30));
      drainAndWait(scheduler);
      time.set(TimeUnit.SECONDS.toNanos(31));
      drainAndWait(scheduler);
      assertThat(log.list).hasSize(2);
      doNothing().when(recovery).acknowledgeTeardown(first);
      time.set(TimeUnit.SECONDS.toNanos(35));
      drainAndWait(scheduler);
      assertThat(log.list).hasSize(3);
      when(recovery.drained()).thenReturn(List.of());
      drainAndWait(scheduler);
      assertThat(log.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .containsExactly(
              "Will retry session teardown",
              "Session teardown still pending (failures=11)",
              "Session teardown recovered (failures=11)");
    } finally {
      logger.detachAppender(log);
      log.stop();
    }
  }

  @Test
  void teardownLooksUpTheTransitionWithLocalLockAndStatementLimits() {
    var statements = new ArrayList<String>();
    var transition = UUID.randomUUID();
    var db =
        DSL.using(
            new MockConnection(context -> {
              String sql = context.sql();
              statements.add(sql);
              var postgres = DSL.using(SQLDialect.POSTGRES);
              var id = DSL.field("transition_id", UUID.class);
              var rows = postgres.newResult(id);
              if (sql.contains("select transition_id"))
                rows.add(postgres.newRecord(id).values(transition));
              return new MockResult[] {new MockResult(rows.size(), rows)};
            }),
            SQLDialect.POSTGRES);
    var roster = new RegionRoster(db, "pod", 250);
    var registrations = mock(RegionalLeaseOwner.class);
    when(registrations.registered(REGION)).thenReturn(Optional.of(SEVEN));
    var teardown = mock(AdmittedGameplayTeardown.class);
    when(teardown.end(transition)).thenReturn(AdmittedGameplayTeardown.Outcome.ENDED);
    var connections = roster.connections(teardown, registrations);
    statements.clear();
    connections.teardown(roster.address(SEVEN, NORTH.getPlayer().getSessionId(), "1"));
    assertThat(statements)
        .satisfiesExactly(
            sql -> assertThat(sql).contains("read committed"),
            sql ->
                assertThat(sql)
                    .contains("'lock_timeout','500ms',true", "'statement_timeout','2s',true"),
            sql -> assertThat(sql).contains("select transition_id", "binding_generation"));
    verify(teardown).end(transition);
  }

  @Test
  void fourFailedLookupsFreeTheWorkersForAnotherSessionBeforeRetry() {
    var page = IntStream.rangeClosed(1, 5).mapToObj(RegionSchedulerTest::generation).toList();
    var busy = page.subList(0, 4);
    var healthy = page.getLast();
    var entered = new CountDownLatch(4);
    var cleaned = ConcurrentHashMap.<Thread>newKeySet();
    var reused = new AtomicInteger();
    when(recovery.drained()).thenReturn(page, busy, busy);
    doAnswer(
            call -> {
              Address address = call.getArgument(0);
              if (time.get() == 0 && busy.contains(address)) {
                try {
                  entered.countDown();
                  if (!entered.await(2, TimeUnit.SECONDS))
                    throw new AssertionError("Expected four workers");
                  throw new org.jooq.exception.DataAccessException("Statement timeout");
                } finally {
                  cleaned.add(Thread.currentThread());
                }
              }
              if (address.equals(healthy) && cleaned.contains(Thread.currentThread())) {
                reused.incrementAndGet();
              }
              return null;
            })
        .when(sessions)
        .teardown(any());
    try (var scheduler = clock(250)) {
      drainAndWait(scheduler);
      assertThat(cleaned).hasSize(4);
      assertThat(reused.get()).isOne();
      verify(recovery).acknowledgeTeardown(healthy);
      drainAndWait(scheduler);
      for (var address : busy) {
        verify(sessions).teardown(address);
        verify(recovery, never()).acknowledgeTeardown(address);
      }
      time.set(TimeUnit.SECONDS.toNanos(1));
      drainAndWait(scheduler);
      for (var address : busy) {
        verify(sessions, times(2)).teardown(address);
        verify(recovery).acknowledgeTeardown(address);
      }
    }
  }

  @Test
  void aDueRetryGetsABoundedShareOfASteadyStreamOfNewTeardowns() throws Exception {
    var slowRetry = generation(1);
    var otherRetry = generation(2);
    var next = new java.util.concurrent.atomic.AtomicLong(3);
    var fresh = new java.util.concurrent.LinkedBlockingQueue<Address>();
    var retryEntered = new CountDownLatch(1);
    var releaseRetry = new CountDownLatch(1);
    var bothRetried = new CountDownLatch(2);
    var backlog = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<Address>());
    backlog.addAll(List.of(slowRetry, otherRetry));
    when(recovery.drained())
        .thenAnswer(call -> {
          synchronized (backlog) {
            return List.copyOf(backlog);
          }
        });
    var steady = new java.util.concurrent.Semaphore(0);
    doAnswer(
            call -> {
              Address address = call.getArgument(0);
              boolean retry = address.equals(slowRetry) || address.equals(otherRetry);
              if (retry && time.get() == 0) throw new IllegalStateException("first attempt");
              if (address.equals(slowRetry)) {
                retryEntered.countDown();
                assertThat(releaseRetry.await(5, TimeUnit.SECONDS)).isTrue();
              }
              if (retry) bothRetried.countDown();
              else {
                // Never finish before the next arrivals are queued, so new work is always waiting.
                assertThat(steady.tryAcquire(5, TimeUnit.SECONDS)).isTrue();
                fresh.add(address);
              }
              return null;
            })
        .when(sessions)
        .teardown(any());
    doAnswer(call -> backlog.remove(call.<Address>getArgument(0)))
        .when(recovery)
        .acknowledgeTeardown(any());
    try (var scheduler = clock(250)) {
      drainAndWait(scheduler);
      time.set(TimeUnit.SECONDS.toNanos(1));
      Runnable arrive =
          () -> {
            for (int i = 0; i < 8; i++) backlog.add(generation(next.getAndIncrement()));
            scheduler.drain();
          };
      arrive.run();
      // One slow retry holds one worker. The other three keep serving new sessions.
      for (int round = 0; round < 6; round++) {
        arrive.run();
        steady.release(4);
        for (int i = 0; i < 4; i++) assertThat(fresh.poll(5, TimeUnit.SECONDS)).isNotNull();
      }
      assertThat(retryEntered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(bothRetried.getCount()).isEqualTo(2);
      releaseRetry.countDown();
      for (int round = 0; round < 6; round++) {
        arrive.run();
        steady.release(4);
        for (int i = 0; i < 4; i++) assertThat(fresh.poll(5, TimeUnit.SECONDS)).isNotNull();
      }
      assertThat(bothRetried.await(5, TimeUnit.SECONDS)).isTrue();
      // New work was still waiting throughout.
      assertThat(backlog).hasSizeGreaterThan(20);
      steady.release(1000);
      // Closing interrupts what is left after two seconds, which a busy machine can need.
      awaitTeardowns(scheduler);
    }
  }

  @Test
  void independentTeardownsRunTogether() throws Exception {
    var first = generation(3);
    var second = generation(4);
    var both = new CountDownLatch(2);
    when(recovery.drained()).thenReturn(List.of(first, second));
    org.mockito.Mockito.doAnswer(
            call -> {
              both.countDown();
              if (!both.await(2, TimeUnit.SECONDS))
                throw new IllegalStateException("Serialized teardown");
              return null;
            })
        .when(sessions)
        .teardown(any());
    try (var scheduler = clock(250)) {
      drainAndWait(scheduler);
      verify(recovery).acknowledgeTeardown(first);
      verify(recovery).acknowledgeTeardown(second);
    }
  }

  @Test
  void fullPageReadsTheNextImmediatelyWithoutRetryingWrappedNotices() {
    var result =
        new Result(
            Optional.empty(),
            NORTH.getCommandId(),
            State.NEVER,
            Optional.empty(),
            "",
            Optional.empty(),
            Optional.empty());
    var notices =
        IntStream.range(0, 129)
            .mapToObj(
                i -> new Notice("notice" + i, RecipientKind.SERVICE, "producer", List.of(result)))
            .toList();
    when(recovery.pending(128))
        .thenReturn(notices.subList(0, 128))
        .thenReturn(List.of(notices.getLast(), notices.getFirst()));
    when(sessions.deliver(any())).thenReturn(true);
    when(sessions.deliver(notices.getFirst())).thenReturn(false);
    try (var scheduler = clock(250)) {
      scheduler.deliver();
      verify(recovery, times(2)).pending(128);
      verify(sessions, times(129)).deliver(any());
      verify(recovery)
          .acknowledgeNotices(notices.subList(1, 128).stream().map(Notice::id).toList());
      verify(recovery).acknowledgeNotices(List.of("notice128"));
    }
  }

  @Test
  void serviceNoticeHasNoSessionAndRemainsUntilPositiveReceipt() {
    var result =
        new Result(
            Optional.empty(),
            NORTH.getCommandId(),
            State.NEVER,
            Optional.empty(),
            "",
            Optional.empty(),
            Optional.empty());
    var notice = new Notice("notice", RecipientKind.SERVICE, "producer", List.of(result));
    var second = new Notice("other", RecipientKind.SERVICE, "producer", List.of(result));
    var pending = new Notice("pending", RecipientKind.SERVICE, "producer", List.of(result));
    when(recovery.pending(anyInt())).thenReturn(List.of(notice, second, pending));
    when(sessions.deliver(notice)).thenReturn(false, true);
    when(sessions.deliver(second)).thenReturn(false, true);
    try (var scheduler = clock(250)) {
      scheduler.deliver();
      verify(recovery, never()).acknowledgeNotices(any());
      scheduler.deliver();
      verify(recovery).acknowledgeNotices(List.of("notice", "other"));
    }
  }

  // These cases drive pulses directly; no periodic clock or discovery is started.
  // Drain the whole recovery executor, including any queued INSTALL work, before
  // inspecting the mocks. A single sentinel would not join every worker.
  private static void awaitRecoveryWork(RegionScheduler scheduler) throws Exception {
    var poolField = RegionScheduler.class.getDeclaredField("recovery");
    poolField.setAccessible(true);
    var pool = poolField.get(scheduler);
    var workersField = pool.getClass().getDeclaredField("workers");
    workersField.setAccessible(true);
    var workers = (ExecutorService) workersField.get(pool);
    workers.shutdown();
    assertThat(workers.awaitTermination(5, TimeUnit.SECONDS))
        .as("all submitted recovery work completed")
        .isTrue();
  }

  @Test
  void startupRefusesALeaseTooShortForALaterPlay() {
    assertThatThrownBy(() -> RegionalSchedulingConfiguration.requireLeaseCoversPlay(lease(23_999)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("firemud.regions.lease-ms");
    RegionalSchedulingConfiguration.requireLeaseCoversPlay(lease(24_000));
    RegionalSchedulingConfiguration.requireLeaseCoversPlay(lease(60_000));
    assertThatThrownBy(() ->
            new RegionalSchedulingConfiguration()
                .regionScheduler(null, recovery, null, null, null, null, lease(4_000)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static RegionSettings lease(int millis) {
    return new RegionSettings(250, 80, millis, 8, 2, 4, 4, 3, 256, 128, 8);
  }

  @Test
  void startupRefusesTwoEnginesAndAnInEpochCadenceChange() throws Exception {
    var beans = new DefaultListableBeanFactory();
    beans.registerSingleton("numeric", mock(TickScheduler.class));
    assertThatThrownBy(() ->
            RegionalSchedulingConfiguration.rejectConcurrentEngines().postProcessBeanFactory(beans))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("both");
    try (var scheduler = clock(250)) {
      scheduler.reconcile(List.of(target(REGION, 100)));
      scheduler.pulse();
      awaitRecoveryWork(scheduler);
      verify(leases, never()).acquire(any(), anyLong(), anyLong());
    }

    try (var scheduler = clock(100)) {
      var prior = new Target(REGION, 1, Optional.of(SEVEN), 250);
      for (int pass = 0; pass < 2; pass++) {
        scheduler.reconcile(List.of(prior));
        scheduler.pulse();
      }
      awaitRecoveryWork(scheduler);
      verify(leases, never()).acquire(any(), anyLong(), anyLong());
      verify(recovery, never()).install(any(), any(), anyString());
    }
  }
}
