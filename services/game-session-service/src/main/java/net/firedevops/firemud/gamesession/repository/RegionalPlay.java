package net.firedevops.firemud.gamesession.repository;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionConnections;
import net.firedevops.firemud.gamesession.region.RegionIntake;
import net.firedevops.firemud.gamesession.region.RegionPlayerCommands;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Opens exactly the admission that completed PLAY. A command never borrows lobby credentials. */
public final class RegionalPlay {
  private static final Logger LOG = LoggerFactory.getLogger(RegionalPlay.class);
  private final RegionRoster roster;
  private final PostgresRegionCommands commands;
  // Its own connections, so a full command pool cannot hold up an end or a shutdown.
  private final PostgresRegionCommands recovery;
  private final RegionConnections connections;
  private final ScheduledExecutorService workers;
  private final RegionScheduler scheduler;

  private record EndRetry(Address address, EndReason reason) {}

  private final ConcurrentHashMap<EndRetry, ScheduledFuture<?>> endRetries =
      new ConcurrentHashMap<>();
  private final AdmittedSessions admissions;
  private final RegionIntake intake;
  private final RegionPlayerLook look;
  private final RegionPlayerCommands.Health health;
  private final long stepDelayMs;

  RegionalPlay(
      RegionRoster roster,
      PostgresRegionCommands commands,
      PostgresRegionCommands recovery,
      RegionConnections connections,
      ScheduledExecutorService workers,
      RegionScheduler scheduler,
      AdmittedSessions admissions,
      RegionPlayerLook look,
      long stepDelayMs) {
    this(
        roster,
        commands,
        recovery,
        connections,
        workers,
        scheduler,
        admissions,
        look,
        stepDelayMs,
        null);
  }

  RegionalPlay(
      RegionRoster roster,
      PostgresRegionCommands commands,
      PostgresRegionCommands recovery,
      RegionConnections connections,
      ScheduledExecutorService workers,
      RegionScheduler scheduler,
      AdmittedSessions admissions,
      RegionPlayerLook look,
      long stepDelayMs,
      RegionPlayerCommands.Health health) {
    if (stepDelayMs < 0) throw new IllegalArgumentException("Negative step delay");
    this.roster = roster;
    this.commands = commands;
    this.recovery = recovery;
    this.connections = connections;
    this.workers = workers;
    this.scheduler = scheduler;
    this.admissions = admissions;
    this.intake = new RegionIntake(connections::serves, commands::save, workers, 64);
    this.look = look;
    this.health = health;
    this.stepDelayMs = stepDelayMs;
  }

  @Scheduled(fixedDelay = 1000)
  void recover() {
    // A Pod can overlap its terminating predecessor. Discovery alone authorizes nothing.
    for (var lost : roster.abandoned()) {
      if (connections.superseded(lost)) end(lost, EndReason.DISCONNECTED);
    }
  }

  @Scheduled(fixedDelay = 1000)
  void recoverEnds() {
    for (var pending : recovery.unfinishedEnds()) {
      try {
        recovery.settleEnd(pending);
      } catch (RuntimeException unavailable) {
        LOG.warn("Regional end still awaits settlement");
      }
    }
  }

  public RegionPlayerCommands open(
      OrdinaryGameplayAdmissionOwner.Admitted admitted,
      BooleanSupplier current,
      Consumer<Address> opening) {
    return open(
        admitted.binding(),
        admitted.realmId(),
        admitted.requestId(),
        admitted.observedRoom(),
        admitted.place(),
        current,
        opening);
  }

  RegionPlayerCommands open(
      AdmittedSessions.Binding binding,
      UUID realm,
      UUID request,
      long room,
      BooleanSupplier current,
      Consumer<Address> opening) {
    return open(binding, realm, request, room, null, current, opening);
  }

  private RegionPlayerCommands open(
      AdmittedSessions.Binding binding,
      UUID realm,
      UUID request,
      long room,
      PostgresRegionCommands.Placement place,
      BooleanSupplier current,
      Consumer<Address> opening) {
    var identity = binding.identity();
    var player =
        PlayerExecutionContext.newBuilder()
            .setAccountId(identity.accountId().toString())
            .setTenantId(identity.tenantId().toString())
            .setGameInstanceId(identity.gameInstanceId().toString())
            .setPlayableStateNamespaceId(identity.playableStateNamespaceId().toString())
            .setPlayableStateScope(identity.playableStateScope())
            .setCharacterId(identity.characterId().toString())
            .setRealmId(realm.toString())
            .setSessionId(identity.sessionId())
            .setRequestId(request.toString())
            .build();
    var region =
        CommandRegion.newBuilder()
            .setTenantId(player.getTenantId())
            .setGameInstanceId(player.getGameInstanceId())
            .setRegionId(identity.regionId().toString())
            .build();
    var session = UUID.fromString(identity.sessionId());
    BooleanSupplier served =
        () ->
            current.getAsBoolean()
                && admissions.current(session) instanceof AdmittedSessions.Served live
                && live.binding().equals(binding);
    long epoch = identity.regionEpoch().longValueExact();
    if (room <= 0) throw new IllegalStateException("PLAY has no room");
    var owner = awaitOwner(region, epoch, served, binding);
    var address =
        roster.address(owner, identity.sessionId(), binding.bindingGeneration().toString());
    Supplier<RegionOwner> refresh = () -> roster.owner(region, epoch).orElseThrow();
    // The connection must be able to end this exact binding even if the commit reply is lost.
    opening.accept(address);
    var resumed =
        commands.open(
            owner,
            address,
            player.getPlayableStateNamespaceId(),
            player.getCharacterId(),
            player.getAccountId(),
            32,
            place);
    var context =
        new RegionPlayerCommands.Binding(
            address,
            player,
            resumed.room() == null ? room : resumed.room(),
            resumed.lastSettledSequence(),
            resumed.path(),
            stepDelayMs);
    var result =
        new RegionPlayerCommands(
            context,
            owner,
            () -> connections.local(address) && served.getAsBoolean(),
            () -> scheduler.waiting(region),
            intake,
            look,
            workers,
            refresh,
            health);
    connections.open(result);
    return result;
  }

  /** Discovery runs once a second. Wait only during PLAY, outside a transaction. */
  private RegionOwner awaitOwner(
      CommandRegion region, long epoch, BooleanSupplier served, AdmittedSessions.Binding binding) {
    long start = System.nanoTime();
    boolean stillServed;
    boolean waitInterrupted = false;
    while ((stillServed = served.getAsBoolean())
        && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3)) {
      var owner = roster.owner(region, epoch);
      if (owner.isPresent()
          && connections.current(
              roster.address(
                  owner.get(),
                  binding.identity().sessionId(),
                  binding.bindingGeneration().toString()))) {
        // The lookup can wait for a connection or SQL. Neither limit may be missed because of it.
        stillServed = served.getAsBoolean();
        if (!stillServed || System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(3)) break;
        return owner.get();
      }
      try {
        Thread.sleep(100);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        waitInterrupted = true;
        break;
      }
    }
    if (stillServed && !waitInterrupted) {
      throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
    }
    throw new IllegalStateException("Region is still settling");
  }

  public void end(Address address, EndReason reason) {
    try {
      finishEnd(address, reason);
    } catch (RuntimeException unavailable) {
      // Output is already closed. Keep one retry until PostgreSQL accepts this generation's end.
      if (!workers.isShutdown()) {
        endRetries.computeIfAbsent(
            new EndRetry(address, reason),
            key -> {
              LOG.warn("Regional session end will be retried");
              return workers.scheduleWithFixedDelay(
                  () -> {
                    try {
                      finishEnd(key.address(), key.reason());
                    } catch (RuntimeException retryLater) {
                      // Let the same task retry. Throwing here would cancel it.
                    }
                  },
                  1,
                  1,
                  TimeUnit.SECONDS);
            });
      }
      if (reason == EndReason.LOGOUT) throw unavailable;
    }
  }

  /**
   * Waits until this server owes no teardown that can finish now. A session with saved or sealed
   * work is not ready, so it is left to its successor. The caller bounds the wait by interrupting
   * it.
   */
  public void awaitTeardowns() throws InterruptedException {
    if (!scheduler.requestTeardowns()) return;
    while (scheduler.isRunning()) {
      try {
        // An end that PostgreSQL has not accepted yet still has its own retry.
        if (endRetries.isEmpty()
            && recovery.drained().stream()
                .noneMatch(a -> connections.current(a) || connections.superseded(a))) return;
      } catch (RuntimeException unavailable) {
        // Unconfirmed. Ask again until the caller's limit, which reports it.
      }
      Thread.sleep(100);
    }
  }

  private void finishEnd(Address address, EndReason reason) {
    scheduler.sessionEnded(address, reason);
    var retry = endRetries.remove(new EndRetry(address, reason));
    if (retry != null) retry.cancel(false);
  }
}
