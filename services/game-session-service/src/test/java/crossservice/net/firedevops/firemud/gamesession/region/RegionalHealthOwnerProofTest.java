package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.FIRST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Empty;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Deadline;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.entitymanagement.v1.HealthActor;
import net.firedevops.firemud.entitymanagement.v1.HealthContribution;
import net.firedevops.firemud.entitymanagement.v1.HealthTarget;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.gamelogic.combat.AnnouncedStrike;
import net.firedevops.firemud.gamelogic.combat.CreatureState;
import net.firedevops.firemud.gamelogic.combat.FightAction;
import net.firedevops.firemud.gamelogic.combat.FightResolver;
import net.firedevops.firemud.gamelogic.combat.FightRules;
import net.firedevops.firemud.gamelogic.combat.FightState;
import net.firedevops.firemud.gamelogic.combat.PlayerState;
import net.firedevops.firemud.gamelogic.combat.Strike;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.config.PresentationProperties;
import net.firedevops.firemud.gamesession.presentation.TextPlayerOutputRenderer;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Budget;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

class RegionalHealthOwnerProofTest {
  @Test
  void healthCommitsOnceAcrossBothLostRepliesAndStatusShowsTheRecoveredValue(@TempDir Path scratch)
      throws Exception {
    try (var pg = new PostgreSQLContainer<>(TestContainerImages.postgres())) {
      pg.start();
      RegionalSpeedServices.populate(pg, 1, 1, Optional.empty());
      try (var pool = new HikariDataSource()) {
        pool.setJdbcUrl(pg.getJdbcUrl());
        pool.setUsername(pg.getUsername());
        pool.setPassword(pg.getPassword());
        pool.setConnectionInitSql("SET search_path TO speed,world_management_service,public");
        pool.setMaximumPoolSize(6);
        var db = DSL.using(pool, SQLDialect.POSTGRES);
        prove(scratch, pool, db);
      }
    }
  }

  private static void prove(Path scratch, HikariDataSource pool, DSLContext db) throws Exception {
    var p = db.fetchSingle("select * from players");
    var scope =
        CommandRegion.newBuilder()
            .setTenantId(p.get("tenant", String.class))
            .setGameInstanceId(p.get("instance", String.class))
            .setRegionId(p.get("region", String.class))
            .build();
    var original =
        RegionOwner.newBuilder()
            .setRegion(scope)
            .setRegionEpoch(1)
            .setExecutorFence(UUID.randomUUID().toString())
            .setOwnerCount(1)
            .build();
    var newOwner =
        original.toBuilder()
            .setOwnerCount(2)
            .setExecutorFence(UUID.randomUUID().toString())
            .build();
    var player =
        FIRST.getPlayer().toBuilder()
            .setTenantId(scope.getTenantId())
            .setGameInstanceId(scope.getGameInstanceId())
            .setPlayableStateNamespaceId(p.get("namespace", String.class))
            .setCharacterId(p.get("actor", String.class))
            .setAccountId(p.get("account", String.class))
            .setRealmId(p.get("realm", String.class))
            .setSessionId(p.get("session", String.class))
            .build();
    long room = p.get("room", Long.class);
    var address =
        new Address(
            scope,
            "proof",
            CommandHolder.newBuilder()
                .setSessionId(player.getSessionId())
                .setBindingGeneration("1")
                .setFrontEndGeneration(1)
                .build());
    var store =
        new PostgresRegionCommands(
            db,
            "proof",
            () -> List.of(new Target(scope, 1, Optional.empty(), 250)),
            Duration.ofSeconds(5));
    new CommandHistory(db, Duration.ofSeconds(5)).prepare();
    store.install(store.targets().iterator().next(), original, "1".repeat(64));
    assertThat(store.activate(original, Map.of())).isTrue();
    store.open(
        original,
        address,
        player.getPlayableStateNamespaceId(),
        player.getCharacterId(),
        player.getAccountId(),
        4,
        new PostgresRegionCommands.Placement("Ione", room, 0, 1));
    var command =
        FIRST.toBuilder()
            .setExpectedOwner(original)
            .setPlayer(player)
            .setCommandId(db.fetchSingle("select uuidv7()").get(0, String.class))
            .build();
    store.save(List.of(RegionIntake.Input.move(command, 1000)));
    var turn = CommandTurn.newBuilder().setOwner(original).setTickId(0).build();
    var pick = store.pickOrAdvance(List.of(turn), new Budget(32, 32, 8, 8, 4)).get(turn);
    assertThat(pick.getMovesCount()).isOne();

    try (var services =
        new RegionalSpeedServices(
            scratch, pool, pool, List.of(UUID.fromString(scope.getGameInstanceId())))) {
      var calls = services.calls();
      assertThat(
              calls
                  .settle(
                      SettleRegionRequest.newBuilder()
                          .setInstalling(original)
                          .setNothingForWorld(Empty.getDefaultInstance())
                          .build(),
                      limit())
                  .hasInstalledWithoutMoves())
          .isTrue();
      installEntity(calls, original);
      var proofActors =
          damageProof(db, scope, player.getPlayableStateNamespaceId(), player.getCharacterId());
      var journal = new RegionHealthJournal(db);
      var batch =
          journal
              .seal(
                  pick,
                  calls.plan(pick, limit()),
                  roots -> targets(proofActors, roots.get(command.getCommandId())))
              .orElseThrow();
      var plan = journal.read(original, batch.id()).plan();
      services.allocateHealth(plan, original); // Allocation committed and reply lost.
      var resume = new RegionHealthJournal(db);
      assertThat(resume.read(original, batch.id()).allocation()).isEmpty();
      assertThatThrownBy(() ->
              resume.dispatch(
                  original,
                  batch.id(),
                  (ignored, allocation, writer) -> {
                    throw new AssertionError("Dispatch before allocation commit");
                  }))
          .hasMessage("No durable Entity health allocation");
      var world = batch.world().orElseThrow();
      var moved =
          calls.apply(ApplyMoveBatchRequest.newBuilder().setBatch(world).build(), limit(), false);
      assertThat(moved.hasStored()).isTrue();
      assertThatThrownBy(() -> store.finish(original, batch, Optional.of(moved.getStored())))
          .isInstanceOf(RuntimeException.class);
      assertThat(hp(db, proofActors.getFirst())).isEqualTo(proofActors.getFirst().before());
      var recovered = services.allocateHealth(plan, original);
      resume.recordAllocation(original, plan, recovered);
      var exact = resume.read(original, batch.id()).allocation().orElseThrow();
      assertThat(exact).isEqualTo(recovered);
      assertThatThrownBy(() ->
              resume.dispatch(
                  original,
                  batch.id(),
                  (originalPlan, allocation, writer) -> {
                    services.applyHealth(originalPlan, allocation, writer);
                    throw io.grpc.Status.UNAVAILABLE.asRuntimeException(); // After Entity commits.
                  }))
          .isInstanceOf(io.grpc.StatusRuntimeException.class);
      assertThat(resume.read(original, batch.id()).receipt()).isEmpty();
      assertThatThrownBy(() -> store.finish(original, batch, Optional.of(moved.getStored())))
          .isInstanceOf(RuntimeException.class);

      assertThat(store.install(store.targets().iterator().next(), newOwner, "2".repeat(64)).open())
          .contains(batch);
      var takeover = new RegionHealthJournal(db);
      assertThatThrownBy(() -> takeover.read(original, batch.id()))
          .isInstanceOf(RuntimeException.class);
      installEntity(calls, newOwner);
      var bound = takeover.read(newOwner, batch.id());
      assertThat(bound.plan()).isEqualTo(plan);
      assertThat(bound.allocation()).contains(exact);
      var receipt = takeover.dispatch(newOwner, batch.id(), services::applyHealth);
      assertThat(receipt.getAnswersCount()).isEqualTo(3);
      assertThat(takeover.read(newOwner, batch.id()).receipt()).contains(receipt);
      assertThat(
              takeover.dispatch(
                  newOwner,
                  batch.id(),
                  (ignored, allocation, writer) -> {
                    throw new AssertionError("Dispatch after recording the receipt");
                  }))
          .isEqualTo(receipt);
      var settled =
          calls.settle(
              SettleRegionRequest.newBuilder().setInstalling(newOwner).setOpenBatch(world).build(),
              limit());
      assertThat(settled.getSettled()).isEqualTo(moved.getStored());
      var finished = store.finish(newOwner, batch, Optional.of(settled.getSettled()));
      assertThat(store.finish(newOwner, batch, Optional.of(settled.getSettled())))
          .isEqualTo(finished);
      assertThat(store.activate(newOwner, Map.of())).isTrue();
      for (var target : proofActors) {
        assertThat(hp(db, target)).isEqualTo(target.after());
        assertThat(receipt.getAnswersList())
            .anySatisfy(answer -> {
              assertThat(answer.getActor()).isEqualTo(target.actor());
              assertThat(answer.getValue().getCurrent()).isEqualTo(target.after());
              assertThat(answer.getValue().getRevision()).isOne();
            });
      }
      var neutral = proofActors.getLast();
      assertThat(neutral.before()).isEqualTo(neutral.after());
      assertThat(
              db.fetchSingle("select count(*) from entity_region_health_tick_guard")
                  .get(0, Integer.class))
          .isEqualTo(3);
      assertThatThrownBy(() ->
              services.allocateHealth(
                  plan.toBuilder().setBatchId(UUID.randomUUID().toString()).build(), newOwner))
          .isInstanceOf(RuntimeException.class);

      try (var workers = new ScheduledThreadPoolExecutor(2)) {
        var output = new LinkedBlockingQueue<TextCommandInterpretationResult>();
        var connection =
            new RegionPlayerCommands(
                new RegionPlayerCommands.Binding(address, player, room, 1, 1, 1000),
                newOwner,
                () -> true,
                () -> false,
                new RegionIntake(ignored -> true, store::save, workers, 16),
                services.look(db),
                workers,
                () -> newOwner,
                services.health());
        assertThat(
                connection.receive(
                    new TextCommand(TextCommandType.STATUS, List.of(), "status"), output::add))
            .isTrue();
        var status = output.poll(5, TimeUnit.SECONDS);
        assertThat(status).isNotNull();
        assertThat(status.commandResult().accepted()).isTrue();
        var renderer = new TextPlayerOutputRenderer(new PresentationProperties());
        assertThat(status.outputs().stream().map(renderer::render).toList())
            .containsExactly("Status:\n- health: 17/20", "HP 17/20> ");
      }
    }
  }

  private static void installEntity(RegionCalls calls, RegionOwner owner) {
    assertThat(
            calls
                .settleItems(
                    RegionItemsServiceSettleRegionRequest.newBuilder()
                        .setInstalling(owner)
                        .setNothingForEntity(Empty.getDefaultInstance())
                        .build(),
                    limit())
                .hasInstalledWithoutItems())
        .isTrue();
  }

  private static Deadline limit() {
    return Deadline.after(5, TimeUnit.SECONDS);
  }

  private record TargetHealth(HealthActor actor, int before, int after, int slot) {}

  private static List<TargetHealth> damageProof(
      DSLContext db, CommandRegion region, String namespace, String player) {
    var recovery = Duration.ofSeconds(1);
    var rules =
        new FightRules(
            20,
            11,
            4,
            4,
            recovery,
            recovery,
            2,
            recovery,
            3,
            6,
            recovery,
            recovery,
            recovery,
            recovery,
            recovery,
            6,
            Duration.ofMillis(250));
    var fighter = PlayerState.fresh(rules, 0, 0, Map.of());
    var creature =
        new CreatureState(
            CreatureState.Mode.FIGHTING,
            11,
            0,
            0,
            0,
            Optional.of(new AnnouncedStrike(Strike.RAKE, 0)),
            List.of());
    var resolved =
        new FightResolver(rules)
            .resolve(new FightState(fighter, creature), 0, Optional.of(new FightAction.Hit()), 0);
    return List.of(
        seed(
            db,
            region,
            namespace,
            player,
            1,
            fighter.health(),
            20,
            resolved.state().player().health(),
            0),
        seed(
            db,
            region,
            namespace,
            UUID.randomUUID().toString(),
            0,
            creature.health(),
            11,
            resolved.state().creature().health(),
            1),
        seed(db, region, namespace, UUID.randomUUID().toString(), 0, 6, 9, 6, 2));
  }

  private static TargetHealth seed(
      DSLContext db,
      CommandRegion scope,
      String namespace,
      String actor,
      int floor,
      int before,
      int max,
      int after,
      int slot) {
    db.execute(
        """
        INSERT INTO entity_region_health_state
          (tenant_id,game_instance_id,namespace_id,actor_id,region_id,minimum_hp,current_hp,maximum_hp,revision)
        VALUES (?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?,?,?,0)
        """,
        scope.getTenantId(),
        scope.getGameInstanceId(),
        namespace,
        actor,
        scope.getRegionId(),
        floor,
        before,
        max);
    return new TargetHealth(
        HealthActor.newBuilder().setNamespaceId(namespace).setActorId(actor).build(),
        before,
        after,
        slot);
  }

  private static List<HealthTarget> targets(List<TargetHealth> proofActors, String root) {
    return proofActors.stream()
        .sorted(Comparator.comparing(p -> p.actor().getActorId()))
        .map(p -> {
          var target = HealthTarget.newBuilder().setActor(p.actor()).setExpectedRevision(0);
          var contribution =
              HealthContribution.newBuilder().setCommandRootEffectId(root).setSlot(p.slot());
          if (p.slot() == 2) {
            target
                .addContributions(contribution.setDelta(5))
                .addContributions(contribution.setSlot(3).setDelta(-5));
          } else {
            target.addContributions(contribution.setDelta(p.after() - p.before()));
          }
          return target.build();
        })
        .toList();
  }

  private static int hp(DSLContext db, TargetHealth target) {
    return db.fetchSingle(
            "select current_hp from entity_region_health_state where actor_id=?::uuid",
            target.actor().getActorId())
        .get(0, Integer.class);
  }
}
