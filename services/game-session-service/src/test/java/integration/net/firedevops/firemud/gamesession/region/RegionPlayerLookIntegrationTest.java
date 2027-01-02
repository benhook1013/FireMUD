package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.grpc.StatusRuntimeException;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.command.InspectionNames;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.gamelogic.v1.LookExit;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
import net.firedevops.firemud.gamesession.config.PresentationProperties;
import net.firedevops.firemud.gamesession.presentation.LookViewOutput;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.presentation.TextPlayerOutputRenderer;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook.Pending;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook.Target;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook.View;
import net.firedevops.firemud.gamesession.v1.ActorPlace;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.jdbc.PgStatement;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class RegionPlayerLookIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private final AtomicInteger queries = new AtomicInteger();
  private final RegionLookClient client = mock(RegionLookClient.class);
  private final AtomicBoolean served = new AtomicBoolean(true);
  private final String schema = "look_" + UUID.randomUUID().toString().replace("-", "");
  private DSLContext db;
  private RegionPlayerLook look;

  @BeforeEach
  void start() throws Exception {
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    try (Connection connection = source.getConnection();
        var statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA " + schema);
      connection.setSchema(schema);
      statement.execute(RegionalSpeedServices.commandSchema(schema));
    }
    source.setSchema(schema);
    db = DSL.using(source, SQLDialect.POSTGRES);
    var p = LOOK.getPlayer();
    db.execute(
        """
        INSERT INTO gs_command_region (tenant_id, game_instance_id, region_id, region_epoch,
            executor_fence, owner_server, lease_token_correlation, owner_count, tick_interval_ms, last_tick, last_batch_tick,
            world_work_tick, entity_work_tick, state)
        VALUES (?, ?, ?, 1, 'f', 'owner', repeat('a',64), 1, 250, 9, 8, 8, 3, 'ACTIVE')
        """,
        UUID.fromString(p.getTenantId()),
        UUID.fromString(p.getGameInstanceId()),
        target(0).regionId());
    db.execute(
        """
        INSERT INTO gs_command_session (tenant_id, game_instance_id, namespace_id, actor_id, session_id,
            subject_id, binding_generation, connection_server, front_end_generation, capacity)
        SELECT tenant_id, game_instance_id, ?, ?, ?, ?, 2, 'front', 3, 5 FROM gs_command_region
        """,
        UUID.fromString(p.getPlayableStateNamespaceId()),
        UUID.fromString(p.getCharacterId()),
        UUID.fromString(p.getSessionId()),
        UUID.fromString(p.getAccountId()));
    db.execute(
        """
        INSERT INTO gs_command_actor (tenant_id, game_instance_id, region_id, region_epoch,
            namespace_id, actor_id, open_binding_generation)
        SELECT r.tenant_id, r.game_instance_id, r.region_id, r.region_epoch,
            s.namespace_id, s.actor_id, s.binding_generation
        FROM gs_command_region r CROSS JOIN gs_command_session s
        """);
    look =
        new RegionPlayerLook(
            DSL.using(
                db.configuration()
                    .deriveAppending(
                        ExecuteListener.onExecuteStart(ctx -> queries.incrementAndGet()))),
            client);
  }

  @AfterEach
  void stop() {
    if (db != null) db.dropSchemaIfExists(DSL.name(schema)).cascade().execute();
  }

  @Test
  void finalSnapshotUsesOnlyTheRemainingMilliseconds() {
    var budget = new java.util.concurrent.atomic.AtomicLong();
    var bounded =
        new RegionPlayerLook(
            db.configuration()
                .deriveAppending(
                    ExecuteListener.onExecuteEnd(ctx -> {
                      try {
                        var statement = ctx.statement();
                        if (statement == null) throw new AssertionError("Missing LOOK statement");
                        budget.set(statement.unwrap(PgStatement.class).getQueryTimeoutMs());
                      } catch (java.sql.SQLException failure) {
                        throw new AssertionError(failure);
                      }
                    }))
                .dsl(),
            client);
    assertThat(
            bounded.attempt(
                target(1), 101, "", Deadline.after(750, TimeUnit.MILLISECONDS), served::get))
        .isEqualTo(Pending.WAIT);
    assertThat(budget.get()).isBetween(1L, 750L);
  }

  @Test
  void northEastLookWaitsForTheFirstStepOnlyAndUsesOneSnapshotAndOneCall() {
    assertThat(attempt(2)).isEqualTo(Pending.WAIT);
    save(1, 10);
    assertThat(attempt(2)).isEqualTo(Pending.WAIT);
    save(2, 10);
    assertThat(attempt(2)).isEqualTo(Pending.WAIT);
    int beforeExpiry = queries.get();
    assertThat(look.attempt(target(2), 101, "", Deadline.after(0, TimeUnit.SECONDS), served::get))
        .isEqualTo(Pending.STEP_UNDER_WAY);
    assertThat(queries.get()).isEqualTo(beforeExpiry);
    verifyNoInteractions(client);
    // First step has finished. The next waits for pace until 14. A later command isn't a barrier.
    db.execute("DELETE FROM gs_region_command WHERE session_sequence = 1");
    db.execute("UPDATE gs_region_command SET first_tick = 14");
    db.execute(
        "UPDATE gs_command_region SET last_tick = 10, last_batch_tick = 10, world_work_tick = 10");
    save(3, 11);
    queries.set(0);
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLookRequest request = call.getArgument(0);
          assertThat(request.getFloor().getCommittedTick()).isEqualTo(10);
          assertThat(request.getWorld().getLastWorkTick()).isEqualTo(10);
          assertThat(request.getEntity().getLastWorkTick()).isEqualTo(3);
          assertThat(request.getEntity().getNoLaterWorkThroughTick()).isEqualTo(10);
          assertThat(request.getPlayer()).isEqualTo(LOOK.getPlayer());
          return answer(request);
        });
    var view = (View) attempt(2);
    // World corrects the hint from 101 to 102, so the read is made once more for that room.
    assertThat(queries.get()).isEqualTo(2);
    verify(client, times(2)).look(any(), any());
    assertThat(view.room()).isEqualTo(102);
    assertThat(view.finishedThrough()).isOne();
    assertThat(view.output())
        .isEqualTo(new LookTextRenderer().toPlayerOutput(answer(LOOK, 102).getLook()));
    var renderer =
        new TextPlayerOutputRenderer(
            new PresentationProperties(
                "en-NZ",
                PresentationProperties.ColorMode.NONE,
                false,
                new PresentationProperties.Prompt(false, true, 150L)));
    assertThat(renderer.render(view.output()))
        .isEqualTo(
            "Room: Mill Pond (ID: R-102)\n"
                + "Short: Still water.\n"
                + "Long: Still water.\n"
                + "Exits: north (path)\n"
                + "Entities:");
  }

  @Test
  void northLookWaitsThroughSeal() {
    save(1, 10);
    assertThat(attempt(1)).isEqualTo(Pending.WAIT);
    seal();
    assertThat(attempt(1)).isEqualTo(Pending.WAIT);
    verifyNoInteractions(client);
    finishRefusedStep();
    assertThat(attempt(1))
        .isInstanceOfSatisfying(View.class, view -> assertThat(view.room()).isEqualTo(102));
  }

  @Test
  void aTransferredBindingWaitsForInheritedStepsEvenBeforeTypingItsFirstCommand() {
    save(1, 10);
    db.execute("UPDATE gs_command_session SET binding_generation = 3");
    db.execute(
        "UPDATE gs_command_actor SET open_binding_generation = 3, last_settled_sequence = 0");
    stopped(target(1));
    var old = target(0);
    var successor =
        new Target(
            old.player(),
            old.holder().toBuilder().setBindingGeneration("3").build(),
            old.server(),
            old.regionId(),
            old.epoch(),
            0);
    assertThat(attempt(successor)).isEqualTo(Pending.WAIT_INHERITED);
    seal();
    assertThat(attempt(successor)).isEqualTo(Pending.WAIT_INHERITED);
    verifyNoInteractions(client);
    finishRefusedStep();
    assertThat(attempt(successor)).isInstanceOf(View.class);
  }

  private void seal() {
    db.execute(
        """
        INSERT INTO gs_command_batch (tenant_id, game_instance_id, region_id, region_epoch, tick_id,
            batch_id, executor_fence, owner_count, member_count, world_count, sealed_at)
        SELECT tenant_id, game_instance_id, region_id, region_epoch, 10, gen_random_uuid(),
            executor_fence, owner_count, 1, 0, now() FROM gs_command_region
        """);
    db.execute(
        """
        UPDATE gs_region_command SET state = 'IN_BATCH', batch_id = (SELECT batch_id FROM gs_command_batch),
            ordinal = 0, plan_cost = 1, step_delay_ms = 1000, plan_refusal = 'closed'
        """);
    db.execute(
        "UPDATE gs_command_region SET open_batch_id = (SELECT batch_id FROM gs_command_batch)");
  }

  private void finishRefusedStep() {
    db.execute("DELETE FROM gs_region_command");
    db.execute("UPDATE gs_command_batch SET finished_at = now()");
    db.execute(
        "UPDATE gs_command_region SET open_batch_id = NULL, last_tick = 10, last_batch_tick = 10");
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLookRequest request = call.getArgument(0);
          assertThat(request.getFloor().getCommittedTick()).isEqualTo(10);
          assertThat(request.getWorld().getLastWorkTick()).isEqualTo(8);
          return answer(request);
        });
  }

  @Test
  void disconnectDuringReadOrSupersededGenerationSuppressesTheView() {
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          served.set(false);
          return answer(LOOK);
        });
    assertThat(attempt(0)).isEqualTo(Pending.STOPPED);
    assertThat(attempt(0)).isEqualTo(Pending.STOPPED);
    served.set(true);
    db.execute("UPDATE gs_command_session SET front_end_generation = 4");
    assertThat(attempt(0)).isEqualTo(Pending.STOPPED);
    verify(client).look(any(), any());
  }

  @Test
  void readsOnlyForTheAdmittedActorAndOriginalConnection() {
    var target = target(0);
    var p = target.player();
    var h = target.holder();
    var region = target.regionId();
    var other = UUID.randomUUID();
    var id = other.toString();
    for (var player :
        List.of(
            p.toBuilder().setAccountId(id).build(),
            p.toBuilder().setCharacterId(id).build(),
            p.toBuilder().setGameInstanceId(id).build(),
            p.toBuilder().setTenantId(id).build(),
            p.toBuilder().setPlayableStateNamespaceId(id).build())) {
      stopped(new Target(player, h, "front", region, 1, 0));
    }
    stopped(new Target(p, h, "front", other, 1, 0));
    stopped(new Target(p, h, "front", region, 2, 0));
    stopped(new Target(p, h, "other", region, 1, 0));
    stopped(new Target(p, h.toBuilder().setBindingGeneration("3").build(), "front", region, 1, 0));
    stopped(
        new Target(
            p.toBuilder().setSessionId(id).build(),
            h.toBuilder().setSessionId(id).build(),
            "front",
            region,
            1,
            0));
    db.execute("UPDATE gs_command_session SET end_reason = 'LOGOUT'");
    stopped(target);
    verifyNoInteractions(client);
  }

  private void stopped(Target target) {
    assertThat(look.attempt(target, 101, "", Deadline.after(2, TimeUnit.SECONDS), served::get))
        .isEqualTo(Pending.STOPPED);
  }

  @Test
  void refusesAProofForAnotherEpochOrAViewFromAnotherInstance() {
    var good = answer(LOOK, 101);
    var wrongProof =
        good.getWorld().toBuilder()
            .setFloor(good.getWorld().getFloor().toBuilder().setRegionEpoch(2));
    var wrongRoom =
        good.getLook().getRoomInstance().toBuilder()
            .setGameInstanceId(UUID.randomUUID().toString());
    when(client.look(any(), any()))
        .thenReturn(
            good.toBuilder().setWorld(wrongProof).build(),
            good.toBuilder()
                .setLook(good.getLook().toBuilder().setRoomInstance(wrongRoom))
                .build());
    assertThatThrownBy(() -> attempt(0)).isInstanceOf(StatusRuntimeException.class);
    assertThatThrownBy(() -> attempt(0)).isInstanceOf(StatusRuntimeException.class);
  }

  @Test
  void aCorrectedRoomIsReadAgainWithItsOwnPeople() {
    crowd();
    db.execute(
        "UPDATE gs_command_actor SET room_instance_id = 101, location_version = 1,"
            + " lifecycle_epoch = 1 WHERE display_name IS NULL");
    var asked = new java.util.ArrayList<ResolveRegionLookRequest>();
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          asked.add(call.getArgument(0));
          return answer(call.getArgument(0));
        });
    assertThat(attempt(0))
        .isInstanceOfSatisfying(
            View.class,
            view -> {
              assertThat(view.room()).isEqualTo(102);
              assertThat(shown(view).players()).isEqualTo("Person24 is here.");
            });
    assertThat(asked).hasSize(2);
    assertThat(asked.getLast().getFloor().getRoomInstanceId()).isEqualTo(102);
  }

  @Test
  void inventoryUsesTheAdmittedActorsEntityProofAndSuppressesTheEndedConnection() {
    var asked =
        new java.util.ArrayList<net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest>();
    when(client.inventory(any(), any()))
        .thenAnswer(call -> {
          net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest request = call.getArgument(0);
          asked.add(request);
          var read = request.getRead();
          return net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse.newBuilder()
              .setProof(RegionLookEvidence.proof(read, read.getWork().getLastWorkTick(), "e"))
              .addItems(
                  ItemFact.newBuilder()
                      .setHolder(ItemFact.Holder.HOLDER_CARRIED)
                      .setQuantity(1)
                      .setKind(ItemKind.newBuilder().setName("a lamp").setPlural("lamps")))
              .addItems(
                  ItemFact.newBuilder()
                      .setHolder(ItemFact.Holder.HOLDER_CARRIED)
                      .setQuantity(6)
                      .setKind(ItemKind.newBuilder().setName("a coin").setPlural("coins")))
              .build();
        });
    var target = target(0);
    assertThat(look.inventory(target, 101, patient(), served::get))
        .isInstanceOfSatisfying(
            View.class,
            view ->
                assertThat(view.output())
                    .isEqualTo(PlayerOutput.message("You are carrying a lamp and 6 coins.")));
    assertThat(asked)
        .singleElement()
        .satisfies(request -> assertThat(request.getRead().getPlayer()).isEqualTo(target.player()));
    served.set(false);
    assertThat(look.inventory(target, 101, patient(), served::get)).isEqualTo(Pending.STOPPED);
    assertThat(asked).hasSize(1);
    verify(client, times(0)).look(any(), any());
  }

  @Test
  void aSecondCorrectionFailsTheReadInsteadOfShowingAnEmptyRoom() {
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLookRequest request = call.getArgument(0);
          return ResolveRegionLookResponse.newBuilder()
              .setCorrectedRoomInstanceId(request.getFloor().getRoomInstanceId() + 1)
              .build();
        });
    assertThatThrownBy(() -> attempt(0)).isInstanceOf(StatusRuntimeException.class);
    verify(client, times(2)).look(any(), any());
  }

  @Test
  void theAwayMarkGivesUpOnALockedSessionRow() throws Exception {
    var target = target(0);
    var address =
        new RegionCommands.Address(LOOK.getFloor().getRegion(), target.server(), target.holder());
    try (var blocker =
        java.sql.DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("SELECT 1 FROM " + schema + ".gs_command_session FOR UPDATE");
        long start = System.nanoTime();
        assertThatThrownBy(() -> look.away(target.player(), address, true))
            .isInstanceOf(org.jooq.exception.DataAccessException.class);
        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
      }
      blocker.rollback();
    }
    assertThat(look.away(target.player(), address, true)).isTrue();
  }

  /** Twenty-three people here, one next door and one here who has gone. */
  private void crowd() {
    db.execute(
        """
        WITH people AS (SELECT n, gen_random_uuid() AS id FROM generate_series(1, 25) n), sessions AS (
          INSERT INTO gs_command_session (tenant_id, game_instance_id, namespace_id, actor_id, session_id,
              subject_id, binding_generation, connection_server, front_end_generation, capacity, away, end_reason)
          SELECT r.tenant_id, r.game_instance_id, s.namespace_id, p.id, gen_random_uuid(), gen_random_uuid(),
              1, 'front', 3, 5, p.n = 1, CASE WHEN p.n = 25 THEN 'LOGOUT' END
          FROM gs_command_region r CROSS JOIN gs_command_session s CROSS JOIN people p)
        INSERT INTO gs_command_actor (tenant_id, game_instance_id, region_id, region_epoch, namespace_id,
            actor_id, open_binding_generation, display_name, room_instance_id, location_version, lifecycle_epoch)
        SELECT r.tenant_id, r.game_instance_id, r.region_id, r.region_epoch, a.namespace_id, p.id, 1,
            'Person' || p.n, CASE WHEN p.n = 24 THEN 102 ELSE 101 END, 1, 1
        FROM gs_command_region r CROSS JOIN gs_command_actor a CROSS JOIN people p
        """);
  }

  @Test
  void oneStatementAlsoNamesTheConnectedPeopleInTheRoom() {
    crowd();
    // Person2 is on record here, but World has a newer place for them.
    db.execute("UPDATE gs_command_actor SET place_stale = true WHERE display_name = 'Person2'");
    when(client.look(any(), any())).thenAnswer(call -> answer(call.getArgument(0), 101));
    var line = shown((View) attempt(0)).players();
    // Person1 is away. Names go by ID, so they may be among the 20 named or the 2 counted.
    assertThat(line).endsWith(" and 2 others are here.").doesNotContain("Person1,", "Person1 and");
    var named = List.of(line.replace(" and 2 others are here.", "").split(", "));
    assertThat(named).hasSize(20).doesNotContain("Person2", "Person24", "Person25");
    assertThat(queries.get()).isOne();
  }

  @Test
  void examineMatchesTheRoomPopulationWithoutChangingTheLookDisplayLimit() {
    crowd();
    when(client.look(any(), any())).thenAnswer(call -> answer(call.getArgument(0), 101));
    var line = shown((View) attempt(0)).players();
    // Find one of the ordinary players counted rather than named in the LOOK summary.
    var names = List.of(line.split("[,\\s]+"));
    var omitted =
        java.util.stream.IntStream.rangeClosed(2, 23)
            .mapToObj(n -> "Person" + n)
            .filter(name -> !names.contains(name))
            .findFirst()
            .orElseThrow();
    var move =
        PickedMove.newBuilder()
            .setPlayer(target(0).player())
            .setPlace(ActorPlace.newBuilder().setRoomInstanceId(101))
            .setAction(
                PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_EXAMINE).setItem(omitted))
            .build();
    var pick =
        PlanMovesRequest.newBuilder().setTurn(RegionCommandExamples.TURN).addMoves(move).build();
    assertThat(
            InspectionNames.player(
                pick.toBuilder().addAllActors(RegionAudience.forPlanning(db, pick)).build(), move))
        .isEqualTo(omitted);
    assertThat(shown((View) attempt(0)).players()).isEqualTo(line);
  }

  @Test
  void everyoneWhoArrivedSeesTheirRoomAndThePeopleThereFromOneReadAndOneCall() throws Exception {
    crowd();
    db.execute(
        "UPDATE gs_command_actor SET room_instance_id = 101, location_version = 1,"
            + " lifecycle_epoch = 1, display_name = 'Ash' WHERE display_name IS NULL");
    // The last one in the next room, two in the crowded one, and one who has just walked on.
    var arrivals =
        List.of(
            new RegionPlayerLook.Arrival(target(0), 101, "en-NZ"),
            new RegionPlayerLook.Arrival(person("Person24"), 102, "mi"),
            new RegionPlayerLook.Arrival(person("Person3"), 101, ""),
            new RegionPlayerLook.Arrival(person("Person4"), 103, ""),
            new RegionPlayerLook.Arrival(person("Person5"), 101, ""));
    var wrong = arrivals.get(4).target().player();
    when(client.looks(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLooksRequest request = call.getArgument(0);
          assertThat(request.getLooksList())
              .extracting(ResolveRegionLookRequest::getPreferredLocale)
              .containsExactly("en-NZ", "mi", "", "");
          var response = ResolveRegionLooksResponse.newBuilder();
          for (var asked : request.getLooksList()) {
            var answer = answer(asked, asked.getFloor().getRoomInstanceId()).toBuilder();
            // One player's answer carries another region's proof.
            if (asked.getPlayer().equals(wrong))
              answer.getWorldBuilder().getFloorBuilder().setRegionEpoch(2);
            response.addAnswers(answer);
          }
          return response.build();
        });
    var seen = look.arrivals(arrivals, patient());
    assertThat(seen).hasSize(5);
    var crowded = seen.getFirst().view().get(20, TimeUnit.SECONDS).orElseThrow();
    assertThat(crowded.room()).isEqualTo(101);
    assertThat(shown(crowded).players()).endsWith(" and 3 others are here.");
    assertThat(shown(crowded).players()).doesNotContain("Ash");
    var quiet = seen.get(1).view().get().orElseThrow();
    assertThat(quiet.room()).isEqualTo(102);
    assertThat(shown(quiet).players()).isEmpty();
    var third = seen.get(2).view().get().orElseThrow();
    assertThat(shown(third).players())
        .endsWith(" and 3 others are here.")
        .doesNotContain("Person3,");
    assertThat(List.of(shown(third).players().replace(" and 3 others are here.", "").split(", ")))
        .hasSize(20);
    assertThat(seen.get(3).view().get()).isEmpty();
    assertThat(seen.get(4).view().get()).isEmpty();
    assertThat(queries.get()).isOne();
    verify(client).looks(any(), any());
  }

  @Test
  void anArrivalWaitingForAnEarlierStepOrWithoutItsOwnConnectionHasNoView() throws Exception {
    db.execute(
        "UPDATE gs_command_actor SET room_instance_id = 101, location_version = 1, lifecycle_epoch = 1");
    save(1, 10);
    assertThat(arrive(target(1))).isEmpty();
    db.execute("DELETE FROM gs_region_command");
    db.execute("UPDATE gs_command_session SET front_end_generation = 4");
    assertThat(arrive(target(1))).isEmpty();
    verifyNoInteractions(client);
    db.execute("UPDATE gs_command_session SET front_end_generation = 3");
    when(client.looks(any(), any())).thenThrow(new IllegalStateException("offline"));
    assertThatThrownBy(() -> arrive(target(1)))
        .isInstanceOf(java.util.concurrent.ExecutionException.class);
  }

  @Test
  void aLargeNoticeIsReadInGroupsOfSixtyFour() throws Exception {
    db.execute(
        "UPDATE gs_command_actor SET room_instance_id = 101, location_version = 1, lifecycle_epoch = 1");
    var sizes = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
    when(client.looks(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLooksRequest request = call.getArgument(0);
          sizes.add(request.getLooksCount());
          return ResolveRegionLooksResponse.newBuilder()
              .addAllAnswers(
                  java.util.Collections.nCopies(
                      request.getLooksCount(), ResolveRegionLookResponse.getDefaultInstance()))
              .build();
        });
    var all =
        look.arrivals(
            java.util.Collections.nCopies(65, new RegionPlayerLook.Arrival(target(0), 101, "")),
            patient());
    assertThat(all).hasSize(65);
    for (var one : all) assertThat(one.view().get(20, TimeUnit.SECONDS)).isEmpty();
    assertThat(sizes).containsExactlyInAnyOrder(64, 1);
  }

  /** These check what is read, not how fast a loaded machine reads it. */
  private static Deadline patient() {
    return Deadline.after(20, TimeUnit.SECONDS);
  }

  private java.util.Optional<View> arrive(Target target) throws Exception {
    return look.arrivals(List.of(new RegionPlayerLook.Arrival(target, 101, "")), patient())
        .getFirst()
        .view()
        .get(20, TimeUnit.SECONDS);
  }

  private Target person(String name) {
    var row =
        db.fetchSingle(
            """
            SELECT s.* FROM gs_command_session s JOIN gs_command_actor a
              USING (tenant_id, game_instance_id, namespace_id, actor_id) WHERE a.display_name = ?
            """,
            name);
    var player =
        LOOK.getPlayer().toBuilder()
            .setCharacterId(row.get("actor_id", String.class))
            .setAccountId(row.get("subject_id", String.class))
            .setSessionId(row.get("session_id", String.class))
            .build();
    var holder =
        CommandHolder.newBuilder()
            .setSessionId(player.getSessionId())
            .setBindingGeneration("1")
            .setFrontEndGeneration(3)
            .build();
    return new Target(player, holder, "front", target(0).regionId(), 1, 0);
  }

  private static LookViewOutput shown(View view) {
    return (LookViewOutput) view.output().payload();
  }

  private static Target target(long sequence) {
    var holder =
        CommandHolder.newBuilder()
            .setSessionId(LOOK.getPlayer().getSessionId())
            .setBindingGeneration("2")
            .setFrontEndGeneration(3)
            .build();
    return new Target(
        LOOK.getPlayer(),
        holder,
        "front",
        UUID.fromString(LOOK.getFloor().getRegion().getRegionId()),
        1,
        sequence);
  }

  private RegionPlayerLook.Outcome attempt(long sequence) {
    return attempt(target(sequence));
  }

  private RegionPlayerLook.Outcome attempt(Target target) {
    return look.attempt(target, 101, "", Deadline.after(2, TimeUnit.SECONDS), served::get);
  }

  private void save(long sequence, long tick) {
    db.execute(
        """
        INSERT INTO gs_region_command (tenant_id, game_instance_id, command_id, region_id, region_epoch,
            namespace_id, subject_id, actor_id, session_id, connection_server, front_end_generation, session_sequence,
            command_revision, actor_order, due_tick_id, first_tick, path_number, accepted_at, priority,
            cost, depends_on_place, is_step, playable_state_scope, binding_generation,
            content_fingerprint, normalized_request, source_kind, lane, state)
        SELECT r.tenant_id, r.game_instance_id, uuidv7(), r.region_id, r.region_epoch,
            s.namespace_id, s.subject_id, s.actor_id, s.session_id, s.connection_server, s.front_end_generation,
            ?, 1, ?, ?, ?, 1, now(), 1, 1, true, true, 'SHARED', s.binding_generation,
            sha256('step'::bytea), 'step'::bytea, 'PLAYER', 'ACTION', 'WAITING'
        FROM gs_command_region r CROSS JOIN gs_command_session s
        """,
        sequence,
        sequence,
        tick,
        tick);
    db.execute("UPDATE gs_command_actor SET last_settled_sequence = ?", sequence);
  }

  /** The player is really in 102, whatever room the request names. */
  static ResolveRegionLookResponse answer(ResolveRegionLookRequest request) {
    return request.getFloor().getRoomInstanceId() == 102
        ? answer(request, 102)
        : ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(102).build();
  }

  static ResolveRegionLookResponse answer(ResolveRegionLookRequest request, long room) {
    var floor = request.getFloor().toBuilder().setRoomInstanceId(room);
    var read = LookRead.newBuilder().setFloor(floor).setPlayer(request.getPlayer());
    return ResolveRegionLookResponse.newBuilder()
        .setWorld(
            RegionLookEvidence.proof(
                read.setWork(request.getWorld()).build(),
                request.getWorld().getLastWorkTick(),
                "w"))
        .setEntity(
            RegionLookEvidence.proof(
                read.setWork(request.getEntity()).build(),
                request.getEntity().getLastWorkTick(),
                "e"))
        .setLook(
            LookResult.newBuilder()
                .setRoomName("Mill Pond")
                .setShortDescription("Still water.")
                .setLongDescription("Still water.")
                .setWorldSnapshotId("w")
                .setEntitySnapshotId("e")
                .setLookSnapshotId("composite")
                .addExits(LookExit.newBuilder().setLabel("north").setDescription("path"))
                .setRoomInstance(
                    RoomInstanceRef.newBuilder()
                        .setTenantId(request.getPlayer().getTenantId())
                        .setGameInstanceId(request.getPlayer().getGameInstanceId())
                        .setRoomInstanceId("R-" + room)))
        .build();
  }

  private long rowsRead() {
    return db.fetchSingle(
            """
            SELECT coalesce(sum(seq_tup_read+idx_tup_fetch),0) FROM pg_stat_user_tables
            WHERE schemaname=current_schema() AND relname IN ('gs_command_actor','gs_command_session')
            """)
        .get(0, Long.class);
  }

  /** People who logged out where they stood keep their place, but have no session row. */
  @Test
  void peopleWhoLoggedOutHereDoNotSlowLookOrSpeech() throws Exception {
    db.execute("ALTER TABLE gs_command_actor SET (autovacuum_enabled=false)");
    db.execute(
        "UPDATE gs_command_actor SET display_name='Ash',room_instance_id=101,location_version=1,lifecycle_epoch=1");
    when(client.look(any(), any())).thenAnswer(call -> answer(call.getArgument(0), 101));
    var owner =
        net.firedevops.firemud.common.command.RegionCommandExamples.TURN.getOwner().toBuilder()
            .setRegion(LOOK.getFloor().getRegion())
            .setRegionEpoch(1)
            .build();
    var p = LOOK.getPlayer();
    var pick =
        net.firedevops.firemud.gamelogic.v1.PlanMovesRequest.newBuilder()
            .setTurn(
                net.firedevops.firemud.common.command.RegionCommandExamples.TURN.toBuilder()
                    .setOwner(owner))
            .addMoves(
                net.firedevops.firemud.common.command.RegionCommandExamples.OTHER.toBuilder()
                    .setPlayer(p)
                    .clearDirection()
                    .setAction(
                        net.firedevops.firemud.gamesession.v1.PlayerAction.newBuilder()
                            .setKind(
                                net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_SAY)
                            .setText("hello"))
                    .setPlace(
                        net.firedevops.firemud.gamesession.v1.ActorPlace.newBuilder()
                            .setRoomInstanceId(101)
                            .setLocationVersion(1)
                            .setLifecycleEpoch(1)))
            .build();
    var cost = new long[3][2];
    int[] gone = {0, 2000, 18000};
    for (int i = 0; i < 3; i++) {
      db.execute(
          """
          INSERT INTO gs_command_actor (tenant_id, game_instance_id, region_id, region_epoch, namespace_id,
              actor_id, display_name, room_instance_id, location_version, lifecycle_epoch)
          SELECT r.tenant_id, r.game_instance_id, r.region_id, r.region_epoch, ?, gen_random_uuid(),
              'Gone' || n || '-' || ?, 101, 1, 1 FROM gs_command_region r CROSS JOIN generate_series(1,?) n
          """,
          UUID.fromString(p.getPlayableStateNamespaceId()),
          i,
          gone[i]);
      settle();
      long before = rowsRead();
      long at = System.nanoTime();
      assertThat(attempt(0)).isInstanceOf(View.class);
      long look = (System.nanoTime() - at) / 1000;
      settle();
      cost[i][0] = rowsRead() - before;
      before = rowsRead();
      at = System.nanoTime();
      assertThat(RegionAudience.forPlanning(db, pick)).hasSize(1);
      long pickUs = (System.nanoTime() - at) / 1000;
      settle();
      cost[i][1] = rowsRead() - before;
      System.out.println(
          "CROWD +"
              + gone[i]
              + " LOOK rows="
              + cost[i][0]
              + " us="
              + look
              + " PICK rows="
              + cost[i][1]
              + " us="
              + pickUs);
    }
    assertThat(cost[2][0]).isLessThan(cost[0][0] + 100);
    assertThat(cost[2][1]).isLessThan(cost[0][1] + 100);
  }

  private void settle() throws Exception {
    db.execute("SELECT pg_stat_force_next_flush()");
    Thread.sleep(50);
    db.execute("SELECT pg_stat_clear_snapshot()");
  }
}
