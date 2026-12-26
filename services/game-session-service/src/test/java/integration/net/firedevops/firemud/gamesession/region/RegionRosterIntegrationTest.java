package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.FIRST;
import static net.firedevops.firemud.common.command.RegionCommandExamples.REGION;
import static net.firedevops.firemud.common.command.RegionCommandExamples.SEVEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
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
      store.install(store.targets().iterator().next(), one, lease.correlation());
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
      var second = new RegionRoster(db, "pod-after", 250);
      var recovery =
          new PostgresRegionCommands(db, "pod-after", second::targets, Duration.ofSeconds(5));
      var target = recovery.targets().iterator().next();
      assertThat(target.prior()).contains(one);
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
        var two =
            one.toBuilder().setExecutorFence(UUID.randomUUID().toString()).setOwnerCount(2).build();
        recovery.install(target, two, successor.correlation());
        assertThat(second.abandoned()).isEmpty();
        assertThat(next.deliver(notice(address))).isFalse();
        assertThat(successor.current()).isTrue();
        assertThat(recovery.activate(two, Map.of())).isTrue();
        assertThat(next.deliver(notice(address))).isFalse();
        successor.activated(two);
        assertThat(second.owner(REGION, epoch)).contains(two);
        assertThat(first.owner(REGION, epoch)).isEmpty();
        assertThat(second.abandoned()).containsExactly(address);
        assertThat(next.deliver(notice(address))).isTrue();
        var newer = second.address(two, actor.getSessionId(), "2");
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
                            two.toBuilder().setOwnerCount(3).build(), actor.getSessionId(), "3"))))
            .isFalse();
        assertThat(next.current(newer)).isTrue();
        successor.retire();
        assertThat(next.deliver(notice(address))).isFalse();
      }
    } finally {
      redis.destroy();
    }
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
