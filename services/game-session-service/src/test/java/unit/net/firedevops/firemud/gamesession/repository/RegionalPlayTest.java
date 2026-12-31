package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionConnections;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class RegionalPlayTest {
  @Test
  void anAccountEndStillRetriesAfterADisconnectHasSucceeded() {
    var workers = mock(ScheduledExecutorService.class);
    var scheduler = mock(RegionScheduler.class);
    var play = play(workers, scheduler);
    var address = mock(Address.class);
    var retry = ArgumentCaptor.forClass(Runnable.class);
    var task = mock(ScheduledFuture.class);
    doReturn(task)
        .when(workers)
        .scheduleWithFixedDelay(retry.capture(), eq(1L), eq(1L), eq(TimeUnit.SECONDS));
    doThrow(new IllegalStateException("unavailable"))
        .doNothing()
        .when(scheduler)
        .sessionEnded(address, EndReason.ENDED_BY_ACCOUNT);

    play.end(address, EndReason.ENDED_BY_ACCOUNT);
    play.end(address, EndReason.DISCONNECTED);
    verify(task, org.mockito.Mockito.never()).cancel(false);
    retry.getValue().run();
    verify(scheduler, times(2)).sessionEnded(address, EndReason.ENDED_BY_ACCOUNT);
    verify(task).cancel(false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void repeatedLogoutsShareOneRetryUntilEitherCallerOrRetrySucceeds(boolean caller) {
    var workers = mock(ScheduledExecutorService.class);
    var scheduler = mock(RegionScheduler.class);
    var play = play(workers, scheduler);
    var address = mock(Address.class);
    var retry = ArgumentCaptor.forClass(Runnable.class);
    var task = mock(ScheduledFuture.class);
    doReturn(task)
        .when(workers)
        .scheduleWithFixedDelay(retry.capture(), eq(1L), eq(1L), eq(TimeUnit.SECONDS));
    var failure = new IllegalStateException("unavailable");
    doThrow(failure)
        .doThrow(failure)
        .doThrow(failure)
        .doNothing()
        .doThrow(failure)
        .when(scheduler)
        .sessionEnded(address, EndReason.LOGOUT);

    assertThatThrownBy(() -> play.end(address, EndReason.LOGOUT)).isSameAs(failure);
    assertThatThrownBy(() -> play.end(address, EndReason.LOGOUT)).isSameAs(failure);
    retry.getValue().run();
    if (caller) play.end(address, EndReason.LOGOUT);
    else retry.getValue().run();
    verify(workers).scheduleWithFixedDelay(retry.getValue(), 1, 1, TimeUnit.SECONDS);
    verify(task).cancel(false);
    assertThatThrownBy(() -> play.end(address, EndReason.LOGOUT)).isSameAs(failure);
    verify(workers, times(2))
        .scheduleWithFixedDelay(
            org.mockito.ArgumentMatchers.any(), eq(1L), eq(1L), eq(TimeUnit.SECONDS));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anOwnerFoundTooLateOrAfterTheAdmissionEndedOpensNothing(boolean late) {
    var roster = mock(RegionRoster.class);
    var commands = mock(PostgresRegionCommands.class);
    var connections = mock(RegionConnections.class);
    var admissions = mock(AdmittedSessions.class);
    var identity = mock(CanonicalGameplayBindingIdentity.class);
    when(identity.accountId()).thenReturn(UUID.randomUUID());
    when(identity.tenantId()).thenReturn(UUID.randomUUID());
    when(identity.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(identity.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
    when(identity.playableStateScope()).thenReturn("scope");
    when(identity.characterId()).thenReturn(UUID.randomUUID());
    when(identity.regionId()).thenReturn(UUID.randomUUID());
    when(identity.sessionId()).thenReturn(UUID.randomUUID().toString());
    when(identity.regionEpoch()).thenReturn(BigInteger.ONE);
    var binding = new AdmittedSessions.Binding(identity, BigInteger.ONE);
    when(admissions.current(any()))
        .thenReturn(new AdmittedSessions.Served(binding, Instant.now().plusSeconds(50)));
    when(connections.current(any())).thenReturn(true);
    var live = new AtomicBoolean(true);
    when(roster.owner(any(), anyLong()))
        .thenAnswer(call -> {
          if (late) Thread.sleep(3_100);
          else live.set(false);
          return Optional.of(RegionOwner.getDefaultInstance());
        });
    var play =
        new RegionalPlay(
            roster,
            commands,
            mock(PostgresRegionCommands.class),
            connections,
            mock(ScheduledExecutorService.class),
            mock(RegionScheduler.class),
            admissions,
            mock(RegionPlayerLook.class),
            1000);
    var opened = new AtomicBoolean();

    assertThatThrownBy(() ->
            play.open(
                binding,
                UUID.randomUUID(),
                UUID.randomUUID(),
                1,
                live::get,
                address -> opened.set(true)))
        .isExactlyInstanceOf(
            late
                ? OrdinaryGameplayAdmissionOwner.RegionStartingException.class
                : IllegalStateException.class);
    assertThat(opened).isFalse();
    verifyNoInteractions(commands);
  }

  @Test
  void aSaveCannotHoldAWorkerOnASilentConnection() throws Exception {
    var pool = mock(DataSource.class);
    var connection = mock(Connection.class);
    when(pool.getConnection()).thenReturn(connection);
    try (var unstubbed = connection.prepareStatement(anyString())) {
      when(unstubbed).thenThrow(new SQLException("Lost", "08006"));
    }
    var runtime = mock(RuntimeIdentity.class);
    when(runtime.serviceInstanceId()).thenReturn("server");
    var commands =
        new RegionalPlayConfiguration()
            .regionCommands(
                DSL.using(pool, SQLDialect.POSTGRES), runtime, mock(RegionRoster.class));

    assertThatThrownBy(() -> commands.save(List.of())).isInstanceOf(DataAccessException.class);

    var order = inOrder(connection);
    order.verify(connection).setNetworkTimeout(any(), eq(5000));
    order.verify(connection).close();
  }

  @Test
  void retainedEndsSettleOnTheRecoveryConnections() {
    var commands = mock(PostgresRegionCommands.class);
    var recovery = mock(PostgresRegionCommands.class);
    var first = mock(Address.class);
    var second = mock(Address.class);
    when(recovery.unfinishedEnds()).thenReturn(List.of(first, second));
    doThrow(new IllegalStateException("unavailable")).when(recovery).settleEnd(first);

    play(
            mock(ScheduledExecutorService.class),
            mock(RegionScheduler.class),
            commands,
            recovery,
            mock(RegionConnections.class))
        .recoverEnds();

    verify(recovery).settleEnd(second);
    verifyNoInteractions(commands);
  }

  @Test
  void shutdownWaitsOnlyForThisServersTeardownsThatCanFinish() throws Exception {
    var scheduler = mock(RegionScheduler.class);
    var commands = mock(PostgresRegionCommands.class);
    var connections = mock(RegionConnections.class);
    var ours = mock(Address.class);
    var older = mock(Address.class);
    var elsewhere = mock(Address.class);
    when(scheduler.requestTeardowns()).thenReturn(true);
    when(scheduler.isRunning()).thenReturn(true);
    when(connections.current(ours)).thenReturn(true);
    when(connections.superseded(older)).thenReturn(true);
    // PostgreSQL lists no session that still has saved or sealed work.
    when(commands.drained())
        .thenReturn(List.of(elsewhere, ours, older))
        .thenThrow(new IllegalStateException("unavailable"))
        .thenReturn(List.of(elsewhere, older))
        .thenReturn(List.of(elsewhere));
    var play = play(mock(ScheduledExecutorService.class), scheduler, commands, connections);

    play.awaitTeardowns();

    verify(commands, times(4)).drained();
    verify(scheduler).requestTeardowns();
  }

  @Test
  void shutdownDoesNotWaitForASchedulerThatHasStopped() throws Exception {
    var scheduler = mock(RegionScheduler.class);
    var commands = mock(PostgresRegionCommands.class);
    play(mock(ScheduledExecutorService.class), scheduler, commands, mock(RegionConnections.class))
        .awaitTeardowns();
    verifyNoInteractions(commands);
  }

  private static RegionalPlay play(ScheduledExecutorService workers, RegionScheduler scheduler) {
    return play(
        workers, scheduler, mock(PostgresRegionCommands.class), mock(RegionConnections.class));
  }

  private static RegionalPlay play(
      ScheduledExecutorService workers,
      RegionScheduler scheduler,
      PostgresRegionCommands recovery,
      RegionConnections connections) {
    return play(workers, scheduler, mock(PostgresRegionCommands.class), recovery, connections);
  }

  private static RegionalPlay play(
      ScheduledExecutorService workers,
      RegionScheduler scheduler,
      PostgresRegionCommands commands,
      PostgresRegionCommands recovery,
      RegionConnections connections) {
    return new RegionalPlay(
        mock(RegionRoster.class),
        commands,
        recovery,
        connections,
        workers,
        scheduler,
        mock(AdmittedSessions.class),
        mock(RegionPlayerLook.class),
        1000);
  }
}
