package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.FIRST;
import static net.firedevops.firemud.common.command.RegionCommandExamples.REGION;
import static net.firedevops.firemud.common.command.RegionCommandExamples.SEVEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class RegionRosterIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> PG =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Test
  void anotherPodRestoresTheRegionButCannotDisownAnOverlappingFrontEndUntilActive()
      throws Exception {
    var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    try (var c = source.getConnection();
        var sql = c.createStatement()) {
      sql.execute(RegionalSpeedServices.commandSchema("public"));
    }
    var db = DSL.using(source, SQLDialect.POSTGRES);
    var first = new RegionRoster(db, "pod-before", 250);
    var second = new RegionRoster(db, "pod-after", 250);
    assertThat(second.targets()).isEmpty();
    var epoch = SEVEN.getRegionEpoch();
    first.assigned(REGION, epoch);
    var store = new PostgresRegionCommands(db, "pod-before", first::targets, Duration.ofSeconds(5));
    var redis = RegionalSpeedServices.coordination(REDIS);
    var template = new StringRedisTemplate(redis);
    try (var original = new RegionalLeaseOwner(template, store)) {
      var old =
          first.connections(
              t -> {
                throw new AssertionError("Unexpected teardown");
              },
              original);
      var lease = original.acquire(REGION, epoch, 60000).orElseThrow();
      var one = SEVEN.toBuilder().setOwnerCount(1).build();
      var initial = store.targets().iterator().next();
      old.installing(initial, one);
      store.install(initial, one, lease.correlation());
      old.installed(initial, one);
      assertThat(lease.current()).isTrue();
      assertThat(store.activate(one, Map.of())).isTrue();
      lease.activated(one);
      var actor = FIRST.getPlayer();
      var address = first.address(one, actor.getSessionId(), "1");
      store.open(
          one,
          address,
          actor.getPlayableStateNamespaceId(),
          actor.getCharacterId(),
          actor.getAccountId(),
          32);
      assertThat(old.current(address)).isTrue();
      var socket = org.mockito.Mockito.mock(RegionPlayerCommands.class);
      org.mockito.Mockito.when(socket.address()).thenReturn(address);
      org.mockito.Mockito.when(socket.served()).thenReturn(true);
      old.open(socket);
      // The same process wins the next grant. Its sockets have not moved.
      var retry = store.targets().iterator().next();
      RegionalSpeedServices.expireOnlyGrant(REDIS);
      lease.retire();
      var interrupted = original.acquire(REGION, epoch, 60000).orElseThrow();
      var unseen =
          one.toBuilder().setOwnerCount(2).setExecutorFence(UUID.randomUUID().toString()).build();
      old.installing(retry, unseen);
      store.install(retry, unseen, interrupted.correlation());
      // Lose the SQL reply and the lease before the proposed fence is confirmed.
      RegionalSpeedServices.expireOnlyGrant(REDIS);
      interrupted.retire();
      var reacquired = original.acquire(REGION, epoch, 60000).orElseThrow();
      var resumed =
          one.toBuilder().setOwnerCount(3).setExecutorFence(UUID.randomUUID().toString()).build();
      retry = store.targets().iterator().next();
      // A third fence is proposed but never commits. The predecessor is still unseen.
      var abandoned = resumed.toBuilder().setExecutorFence(UUID.randomUUID().toString()).build();
      old.installing(retry, abandoned);
      retry = store.targets().iterator().next();
      assertThat(retry.prior()).contains(unseen);
      old.installing(retry, resumed);
      old.installing(retry, resumed);
      store.install(retry, resumed, reacquired.correlation());
      assertThat(reacquired.current()).isTrue();
      old.installed(retry, resumed);
      assertThat(first.address(resumed, actor.getSessionId(), "1")).isEqualTo(address);
      assertThat(old.probe(address)).isEqualTo(HolderEvidence.SERVED);
      assertThat(old.deliver(notice(address))).isFalse();
      assertThat(store.activate(resumed, Map.of())).isTrue();
      reacquired.activated(resumed);
      assertThat(old.current(address)).isTrue();
      assertThat(first.abandoned()).isEmpty();
      assertThat(old.superseded(address)).isFalse();
      // No assignment notification reached the replacement after it read the empty roster.
      second.refresh();
      var recovery =
          new PostgresRegionCommands(db, "pod-after", second::targets, Duration.ofSeconds(5));
      var target = recovery.targets().iterator().next();
      assertThat(target.prior()).contains(resumed);
      try (var replacement = new RegionalLeaseOwner(template, recovery)) {
        var next =
            second.connections(
                t -> {
                  throw new AssertionError("Unexpected teardown");
                },
                replacement);
        assertThat(replacement.acquire(REGION, epoch, 60000)).isEmpty();
        assertThat(second.abandoned()).isEmpty();
        assertThat(next.probe(address)).isEqualTo(HolderEvidence.NO_REPLY);
        assertThat(next.deliver(notice(address))).isFalse();
        assertThatThrownBy(() -> next.teardown(address)).isInstanceOf(IllegalStateException.class);
        // The old process remains alive and has not yet observed the loss of its grant.
        RegionalSpeedServices.expireOnlyGrant(REDIS);
        var successor = replacement.acquire(REGION, epoch, 60000).orElseThrow();
        var newOwner =
            resumed.toBuilder()
                .setExecutorFence(UUID.randomUUID().toString())
                .setOwnerCount(4)
                .build();
        next.installing(target, newOwner);
        assertThat(next.probe(address)).isEqualTo(HolderEvidence.NO_REPLY);
        recovery.install(target, newOwner, successor.correlation());
        assertThat(second.abandoned()).isEmpty();
        assertThat(next.deliver(notice(address))).isFalse();
        assertThat(successor.current()).isTrue();
        next.installed(target, newOwner);
        assertThat(next.probe(address)).isEqualTo(HolderEvidence.CRASHED);
        assertThat(next.deliver(notice(address))).isFalse();
        assertThat(recovery.activate(newOwner, Map.of())).isTrue();
        assertThat(next.deliver(notice(address))).isFalse();
        successor.activated(newOwner);
        assertThat(second.owner(REGION, epoch)).contains(newOwner);
        assertThat(first.owner(REGION, epoch)).isEmpty();
        assertThat(second.abandoned()).containsExactly(address);
        assertThat(next.deliver(notice(address))).isTrue();
        var newer = second.address(newOwner, actor.getSessionId(), "2");
        assertThat(newer.server()).isEqualTo(address.server());
        assertThat(old.deliver(notice(newer))).isFalse();
        assertThat(old.current(address)).isFalse();
        assertThat(old.current(newer)).isFalse();
        assertThat(old.deliver(notice(address))).isFalse();
        assertThat(next.current(newer)).isTrue();
        assertThat(
                next.deliver(
                    notice(
                        second.address(
                            newOwner.toBuilder().setOwnerCount(5).build(),
                            actor.getSessionId(),
                            "3"))))
            .isFalse();
        assertThat(next.current(newer)).isTrue();
        successor.retire();
        assertThat(next.deliver(notice(address))).isFalse();
      }
    } finally {
      redis.destroy();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aProvenEpochChangeEndsTheOldPlayEvenOnTheSameServer(boolean lostReply) throws Exception {
    var schema = "epoch_" + lostReply;
    var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    try (var c = source.getConnection();
        var sql = c.createStatement()) {
      sql.execute("create schema " + schema);
      c.setSchema(schema);
      sql.execute(RegionalSpeedServices.commandSchema(schema));
    }
    source.setSchema(schema);
    var db = DSL.using(source, SQLDialect.POSTGRES);
    var roster = new RegionRoster(db, "pod", 250);
    var leases = mock(RegionalLeaseOwner.class);
    var connections =
        roster.connections(
            t -> {
              throw new AssertionError("Unexpected teardown");
            },
            leases);
    var store = new PostgresRegionCommands(db, "pod", roster::targets, Duration.ofSeconds(5));
    roster.assigned(REGION, 1);
    var first = SEVEN.toBuilder().setOwnerCount(1).build();
    var target = store.targets().iterator().next();
    connections.installing(target, first);
    store.install(target, first, "1".repeat(64));
    connections.installed(target, first);
    assertThat(store.activate(first, Map.of())).isTrue();
    when(leases.registered(REGION)).thenReturn(Optional.of(first));
    var actor = FIRST.getPlayer();
    var address = roster.address(first, actor.getSessionId(), "1");
    store.open(
        first,
        address,
        actor.getPlayableStateNamespaceId(),
        actor.getCharacterId(),
        actor.getAccountId(),
        32);
    var workers = mock(ScheduledExecutorService.class);
    var intake = mock(RegionIntake.class);
    var look = mock(RegionPlayerLook.class);
    var socket =
        new RegionPlayerCommands(
            new RegionPlayerCommands.Binding(address, actor, 101, 0, 1, 1000),
            first,
            () -> true,
            () -> false,
            intake,
            look,
            workers,
            () -> roster.owner(REGION, 1).orElseThrow());
    connections.open(socket);
    var move = new TextCommand(TextCommandType.MOVE, List.of("north"), "north");
    assertThat(socket.receive(move, ignored -> true)).isTrue();
    var queued = ArgumentCaptor.forClass(Runnable.class);
    verify(workers).execute(queued.capture());

    roster.assigned(REGION, 2);
    target = store.targets().iterator().next();
    var next = first.toBuilder().setRegionEpoch(2).setOwnerCount(2).setExecutorFence("b").build();
    connections.installing(target, next);
    store.install(target, next, "2".repeat(64));
    if (lostReply) {
      target = store.targets().iterator().next();
      next = next.toBuilder().setOwnerCount(3).setExecutorFence("c").build();
      connections.installing(target, next);
      store.install(target, next, "3".repeat(64));
    }
    assertThat(connections.probe(address)).isEqualTo(HolderEvidence.SERVED);
    connections.installed(target, next);
    assertThat(roster.address(next, actor.getSessionId(), "2").holder().getFrontEndGeneration())
        .isEqualTo(2);
    assertThat(socket.served()).isFalse();
    assertThat(socket.receive(move, ignored -> true)).isFalse();
    assertThat(
            socket.receive(
                new TextCommand(TextCommandType.LOOK, List.of(), "look"), ignored -> true))
        .isFalse();
    queued.getValue().run();
    verifyNoInteractions(intake, look);
    assertThat(connections.probe(address)).isEqualTo(HolderEvidence.CRASHED);
    assertThat(roster.abandoned()).isEmpty();
    when(leases.registered(REGION)).thenReturn(Optional.of(next));
    assertThat(connections.deliver(notice(address))).isFalse();
    assertThat(store.activate(next, Map.of())).isTrue();
    when(leases.confirms(next, "pod")).thenReturn(true);
    assertThat(roster.abandoned()).containsExactly(address);
    assertThat(connections.deliver(notice(address))).isTrue();
  }

  @Test
  void aRestartedServerFindsARegionWhoseTakeoverDiedHalfway() throws Exception {
    var schema = "halfway";
    var source =
        new DriverManagerDataSource(
            PG.getJdbcUrl() + "&currentSchema=" + schema, PG.getUsername(), PG.getPassword());
    try (var c = source.getConnection();
        var sql = c.createStatement()) {
      sql.execute("create schema " + schema);
      sql.execute(RegionalSpeedServices.commandSchema(schema));
    }
    var db = DSL.using(source, SQLDialect.POSTGRES);
    var before = new RegionRoster(db, "pod-before", 250);
    before.assigned(REGION, SEVEN.getRegionEpoch());
    var store =
        new PostgresRegionCommands(db, "pod-before", before::targets, Duration.ofSeconds(5));
    var owner = SEVEN.toBuilder().setOwnerCount(1).build();
    store.install(store.targets().iterator().next(), owner, "1".repeat(64));
    assertThat(store.activate(owner, Map.of())).isTrue();

    var taken = store.targets().iterator().next();
    var next = owner.toBuilder().setOwnerCount(2).setExecutorFence("next").build();
    try (var intake = source.getConnection();
        var sql = intake.createStatement()) {
      intake.setAutoCommit(false);
      sql.execute("select from gs_command_region for key share");
      assertThatThrownBy(() -> store.install(taken, next, "2".repeat(64)))
          .isInstanceOf(RuntimeException.class);
      intake.rollback();
    }
    assertThat(db.fetchValue("select state from gs_command_region")).isEqualTo("CLOSING");

    var after = new RegionRoster(db, "pod-after", 250);
    assertThat(after.targets())
        .singleElement()
        .satisfies(found -> {
          assertThat(found.region()).isEqualTo(REGION);
          assertThat(found.prior()).contains(owner);
        });
    var recovery =
        new PostgresRegionCommands(db, "pod-after", after::targets, Duration.ofSeconds(5));
    var third = next.toBuilder().setExecutorFence("third").build();
    recovery.install(recovery.targets().iterator().next(), third, "3".repeat(64));
    assertThat(recovery.activate(third, Map.of())).isTrue();
  }

  private static Notice notice(Address address) {
    return new Notice(
        UUID.randomUUID().toString(),
        RecipientKind.CONNECTION,
        address.server(),
        List.of(
            new Result(
                Optional.of(address),
                "",
                State.NOT_APPLIED,
                Optional.of(1L),
                "PATH_BROKEN",
                Optional.empty(),
                Optional.empty())));
  }
}
