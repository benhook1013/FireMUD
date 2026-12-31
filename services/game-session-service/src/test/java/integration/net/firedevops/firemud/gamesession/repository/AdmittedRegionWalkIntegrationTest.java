package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.presentation.LookViewOutput;
import net.firedevops.firemud.gamesession.region.CommandHistory;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionPlayerCommands;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.region.RegionSettings;
import net.firedevops.firemud.gamesession.region.RegionalSpeedServices;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Native admission with a controlled Account and two exits in a disposable World. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AdmittedRegionWalkIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Container
  static final PostgreSQLContainer<?> WORLD =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  /** Account's decision lasts 15 seconds from setUp. World's migrations alone can take that. */
  @BeforeAll
  static void migrateWorld() {
    RegionalSpeedServices.migrate(WORLD);
  }

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @Test
  void committedAdmissionHandsItsGrantToTheSchedulerAndWalks() throws Exception {
    var identity = decision.candidate();
    var realm = decision.targetEvidence().realmId();
    var db = fixture.dsl();
    var allowance = Duration.ofSeconds(5);
    new CommandHistory(db, allowance).prepare();
    RegionalSpeedServices.populate(
        WORLD, 1, 1, Optional.of(new RegionalSpeedServices.AdmittedPlayer(identity, realm)));
    var role = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
    role.setUsername(PRINCIPAL);
    var credentials = ownerUri.getCredentialsProvider().resolveCredentials().block(allowance);
    assertThat(credentials).isNotNull();
    role.setPassword(RedisPassword.of(credentials.getPassword()));
    var redis = new LettuceConnectionFactory(role);
    redis.afterPropertiesSet();
    try (var world = new HikariDataSource()) {
      world.setJdbcUrl(WORLD.getJdbcUrl());
      world.setUsername(WORLD.getUsername());
      world.setPassword(WORLD.getPassword());
      world.setConnectionInitSql("SET search_path TO speed,world_management_service,public");
      var projection = DSL.using(world, SQLDialect.POSTGRES);
      try (var services =
              new RegionalSpeedServices(
                  directory, world, projection, List.of(identity.gameInstanceId()));
          var workers = Executors.newScheduledThreadPool(4, Thread.ofVirtual().factory())) {
        repairAccountMember();
        bridge();
        var source = inventory.readOriginalNewFinalAdmissionSource(decision);
        var server = controlledCapacity.selectedOwnerId();
        var roster = new RegionRoster(db, server, 250);
        var commands = new PostgresRegionCommands(db, server, roster::targets, allowance);
        var admissions =
            new AdmittedSessions(
                ignored -> {
                  throw new AssertionError("Background Account check");
                },
                CLOCK);
        var teardowns = new ConcurrentLinkedQueue<UUID>();
        var leases = new RegionalLeaseOwner(new StringRedisTemplate(redis), commands);
        var connections =
            roster.connections(
                transition -> {
                  teardowns.add(transition);
                  return teardowns.size() == 1
                      ? AdmittedGameplayTeardown.Outcome.CLOSING
                      : AdmittedGameplayTeardown.Outcome.ENDED;
                },
                leases);
        var settings = new RegionSettings(250, 80, 60000, 8, 2, 4, 4, 3, 256, 128, 8);
        try (leases;
            var scheduler =
                new RegionScheduler(
                    commands, commands, leases, connections, services.calls(), settings);
            var credential =
                new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
                    source.candidate(), CLOCK);
            var template = credential.template();
            var actual =
                finalOwner()
                    .finalizeOriginalNewOnce(
                        source,
                        template,
                        controlledAccountOpen(),
                        issuerOpen(),
                        controlledCapacity,
                        deadline())) {
          inventory.commitOriginalNewFinalAdmission(actual);
          var proof = credential.selector();
          var receipt = reader().readActualOriginalFinalAdmission(proof, "test");
          assertThat(receipt.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
          var binding = new AdmittedSessions.Binding(identity, decision.bindingGeneration());
          var session =
              admissions.serve(
                  binding, credential.lineage(), actual.continuityExpiresAtMillis(), ignored -> {});
          regionBinding.installation().grant.handoffTo(leases);
          var region =
              CommandRegion.newBuilder()
                  .setTenantId(identity.tenantId().toString())
                  .setGameInstanceId(identity.gameInstanceId().toString())
                  .setRegionId(identity.regionId().toString())
                  .build();
          roster.assigned(region, identity.regionEpoch().longValueExact());
          scheduler.start();
          var play =
              new RegionalPlay(
                  roster,
                  commands,
                  commands,
                  connections,
                  workers,
                  scheduler,
                  admissions,
                  services.look(db),
                  1000);
          var opening = new AtomicReference<Address>();
          var player =
              play.open(
                  binding,
                  realm,
                  proof.requestId(),
                  10001L,
                  () -> true,
                  address -> {
                    assertThat(
                            db.fetchOne(
                                "select 1 from gs_command_session where session_id=?::uuid",
                                address.holder().getSessionId()))
                        .isNull();
                    opening.set(address);
                  });
          assertThat(opening.get()).isEqualTo(player.address());
          look(player, "R-10001");
          assertThat(send(player, "west").commandResult().accepted()).isFalse();
          look(player, "R-10001");
          var arrival = send(player, "north");
          assertThat(arrival.commandResult().accepted()).isTrue();
          assertThat(arrival.outputs()).hasSize(2);
          assertThat(arrival.outputs().getLast().payload())
              .isInstanceOfSatisfying(
                  LookViewOutput.class,
                  view -> {
                    assertThat(view.roomId()).isEqualTo("R-10002");
                    assertThat(view.refreshReason())
                        .isEqualTo(LookViewOutput.RefreshReason.MOVE_REFRESH);
                    assertThat(view.briefRenderingHint())
                        .isEqualTo(LookViewOutput.BriefRenderingHint.PREFER_BRIEF);
                  });
          look(player, "R-10002");
          assertThat(
                  projection
                      .fetchSingle("select runtime_room_instance_id from character_location")
                      .get(0, Long.class))
              .isEqualTo(10002L);
          session.close();
          assertThat(player.served()).isFalse();
          play.end(player.address(), EndReason.DISCONNECTED);
          await()
              .atMost(Duration.ofSeconds(6))
              .untilAsserted(() -> {
                assertThat(teardowns)
                    .containsExactly(fixture.transitionId(), fixture.transitionId());
                assertThat(commands.drained()).isEmpty();
              });
        }
      }
    } finally {
      redis.destroy();
    }
  }

  private static void look(RegionPlayerCommands player, String expected) throws Exception {
    var view = send(player, "look");
    assertThat(view.commandResult().accepted()).isTrue();
    assertThat(view.outputs().getFirst().payload())
        .isInstanceOfSatisfying(
            LookViewOutput.class, room -> assertThat(room.roomId()).isEqualTo(expected));
  }

  private static TextCommandInterpretationResult send(RegionPlayerCommands player, String text)
      throws Exception {
    var result = new CompletableFuture<TextCommandInterpretationResult>();
    var command =
        text.equals("look")
            ? new TextCommand(TextCommandType.LOOK, List.of(), text)
            : new TextCommand(TextCommandType.MOVE, List.of(text), text);
    assertThat(player.receive(command, result::complete)).isTrue();
    return result.get(10, TimeUnit.SECONDS);
  }
}
