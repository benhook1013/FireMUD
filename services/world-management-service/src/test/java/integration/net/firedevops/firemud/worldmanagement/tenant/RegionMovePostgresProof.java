package net.firedevops.firemud.worldmanagement.tenant;

import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.SEVEN;
import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.migration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.protobuf.Empty;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.client.CanonicalMovementDispatchClient;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Actor;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Location;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Move;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayerMovementRepository.Scope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementReceipt;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs from the fixed preset's real placement in an isolated, migrated PostgreSQL schema. */
public final class RegionMovePostgresProof {

  private final DSLContext sql;
  private final AtomicInteger statements = new AtomicInteger();
  private final TransactionTemplate tx;
  private final RegionMoveRepository moves;
  private final WorldPlayerMovementRepository legacy;
  private final WorldFirstWalkInstallationRegistry registry;
  private final UUID instance;
  private final RegionOwner first;
  private final List<PickedMove> players;
  private final MoveRoute north;

  public static void run(
      DriverManagerDataSource source, String schema, UUID instance, long world, UUID placement)
      throws Exception {
    migration(source, schema, "1080").migrate();
    var config = new HikariConfig();
    config.setDataSource(source);
    config.setMaximumPoolSize(5);
    try (var pool = new HikariDataSource(config)) {
      var proof = new RegionMovePostgresProof(pool, instance, world, placement);
      long old = proof.timeGuard();
      var upgrade = migration(source, schema, null);
      upgrade.migrate();
      upgrade.validate();
      long current = proof.timeGuard();
      System.out.printf(
          "World 200 receipt inserts and location updates including destination checks: V1080 %.2f"
              + " ms, typed %.2f ms%n",
          old / 1e6, current / 1e6);
      checkRouteJoinBudget();
      proof.guardColumns();
      proof.firstUse();
      proof.allOrders();
      proof.concurrentSendAndSettle();
      proof.invalidAndMixed();
      proof.measure();
      proof.endedWorld();
    }
  }

  /** The same two statements for the separate many-world plan test. */
  public static List<String> routeQueries() {
    return List.of(RegionMoveLocations.routeQuery(false), RegionMoveLocations.routeQuery(true));
  }

  public static String lockQuery() {
    return RegionMoveLocations.LOCK_ACTORS;
  }

  // The planner can flatten ordinary CTEs. Bound the search between materialization points
  // instead of asserting a time that varies with database load and connection history.
  private static void checkRouteJoinBudget() {
    for (String route : routeQueries()) {
      String query = route.toUpperCase(java.util.Locale.ROOT);
      assertThat(query.split("\\bAS\\s+MATERIALIZED\\s*\\(").length - 1).isEqualTo(4);
      // Each CTE body, both parts of the character lookup and the outer SELECT have their own
      // join search.
      String[] selects = query.split("\\bSELECT\\b");
      assertThat(selects).hasSize(8); // WITH prefix, picks, world, actors (3), sources and exits.
      for (int i = 1; i < selects.length; i++) {
        String group = selects[i];
        assertThat(group.split("\\bJOIN\\b").length - 1).as(group).isLessThanOrEqualTo(2);
      }
    }
  }

  private RegionMovePostgresProof(HikariDataSource pool, UUID instance, long world, UUID placement)
      throws Exception {
    this.instance = instance;
    var manager = new DataSourceTransactionManager(pool);
    tx = new TransactionTemplate(manager);
    sql =
        DSL.using(
            DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES)
                .configuration()
                .derive(ExecuteListener.onExecuteStart(ctx -> statements.incrementAndGet())));
    byte[] artifact;
    try (var input = getClass().getResourceAsStream("/controlled-first-walk-installation.json")) {
      artifact =
          Rfc8785CanonicalJson.canonicalizeUtf8(
              new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
    registry =
        new WorldFirstWalkInstallationRegistry(
            sql,
            manager,
            "playable-dev",
            WorldFirstWalkInstallationArtifact.parse(artifact).installation());
    registry.register(artifact);
    registry.withFirstWalkLaunch(instance, () -> true);
    copyPlacedWorld(world, placement);
    moves = new RegionMoveRepository(sql, manager, new WorldFirstWalkConsumerGuard(registry));
    legacy = new WorldPlayerMovementRepository(sql, manager);
    var location =
        sql.fetchSingle(
            "SELECT * FROM character_location WHERE initial_location_operation_id=?", placement);
    var region =
        CommandRegion.newBuilder()
            .setTenantId(location.get("canonical_tenant_id", String.class))
            .setGameInstanceId(instance.toString())
            .setRegionId(
                sql.fetchSingle("SELECT operational_region_id FROM region_instance")
                    .get(0, String.class))
            .build();
    first = SEVEN.toBuilder().setRegion(region).build();
    var player =
        NORTH.getPlayer().toBuilder()
            .setTenantId(region.getTenantId())
            .setGameInstanceId(instance.toString())
            .setRealmId(location.get("realm_id", String.class))
            .setAccountId(location.get("canonical_account_id", String.class))
            .setPlayableStateNamespaceId(location.get("playable_state_namespace_id", String.class))
            .setPlayableStateScope(location.get("playable_state_scope", String.class));
    players =
        sql.fetch(
                "SELECT character_id FROM character_location ORDER BY entity_created_origin IS NOT"
                    + " NULL,character_id")
            .map(r ->
                NORTH.toBuilder()
                    .setPlayer(player.setCharacterId(r.get(0, String.class)))
                    .setCommandId(v7())
                    .build());
    north = moves.routes(read(first, 0, List.of(players.getFirst()))).getAnswers(0).getRoute();
    assertThat(north.hasFromLocationVersion()).isTrue();
  }

  private void copyPlacedWorld(long world, UUID placement) {
    // Copy the fixed preset's materialized projection only, without launching 200 worlds.
    // Extra actors have controlled provenance.
    tx.executeWithoutResult(status -> {
      sql.execute("SET LOCAL session_replication_role=replica");
      sql.execute(
          "INSERT INTO world_instance SELECT * FROM world_management_service.world_instance WHERE"
              + " id=?",
          world);
      for (String table :
          List.of(
              "world_canonical_instance_association",
              "world_canonical_instance_topology_identity",
              "region_instance")) {
        sql.execute(
            "INSERT INTO "
                + table
                + " SELECT * FROM world_management_service."
                + table
                + " WHERE world_instance_id=?",
            world);
      }
      sql.execute(
          "INSERT INTO room_instance SELECT * FROM world_management_service.room_instance WHERE"
              + " region_instance_id IN (SELECT id FROM region_instance)");
      sql.execute(
          "INSERT INTO room_instance_exit SELECT * FROM world_management_service.room_instance_exit"
              + " WHERE from_room_instance_record_id IN (SELECT id FROM room_instance)");
      // The V1080 benchmark needs the evidence bytes now kept only on the placement operation.
      int copied =
          sql.execute(
              """
              INSERT INTO character_location
              SELECT restored.* FROM world_management_service.character_location l
              JOIN world_management_service.world_canonical_initial_player_location_operation op
                ON op.operation_id = l.initial_location_operation_id
              CROSS JOIN LATERAL jsonb_populate_record(NULL::character_location,
                  to_jsonb(l) || jsonb_build_object(
                      'initial_lifecycle_evidence_bytes', op.original_lifecycle_evidence_bytes)) restored
              WHERE l.initial_location_operation_id=?
              """,
              placement);
      assertThat(copied).isEqualTo(1);
      sql.execute(
          """
          INSERT INTO character_location
          SELECT clone.* FROM character_location l CROSS JOIN generate_series(1,260) i
          CROSS JOIN LATERAL jsonb_populate_record(l, jsonb_build_object(
             'character_id',gen_random_uuid(), 'initial_location_operation_id',gen_random_uuid(),
             'entity_assignment_operation_id',CASE WHEN i%2=0 THEN gen_random_uuid() END,
             'entity_assignment_digest',CASE WHEN i%2=0 THEN repeat('a',64) END,
             'entity_created_origin',CASE WHEN i%2=1 THEN jsonb_build_object(
                'targetNamespace','playable-dev','creationOperationId',gen_random_uuid(),
                'mutationDigest',repeat('b',64),'terminalId',gen_random_uuid(),'terminalSha256',repeat('c',64)) END
          )) clone
          """);
    });
    assertThat(sql.fetchSingle("SHOW session_replication_role").get(0, String.class))
        .isEqualTo("origin");
  }

  private static String v7() {
    var id = UUID.randomUUID();
    return new UUID(
            (id.getMostSignificantBits() & ~0xf000L) | 0x7000L, id.getLeastSignificantBits())
        .toString();
  }

  private static ReadMoveRoutesRequest read(RegionOwner owner, long tick, List<PickedMove> picks) {
    return ReadMoveRoutesRequest.newBuilder()
        .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick))
        .addAllMoves(picks)
        .build();
  }

  private static MoveBatch seal(MoveBatch.Builder builder) {
    var batch = builder.build();
    return builder.setDigest(MoveBatchContract.digest(batch)).build();
  }

  private MoveBatch batch(RegionOwner owner, long tick, int start, int count, String direction) {
    var picks =
        players.subList(start, start + count).stream()
            .map(m -> m.toBuilder().setCommandId(v7()).setDirection(direction).build())
            .toList();
    var request = read(owner, tick, picks);
    var routes = moves.routes(request);
    assertThat(routes.getTurn()).isEqualTo(request.getTurn());
    var batch =
        MoveBatch.newBuilder().setTurn(request.getTurn()).setBatchId(UUID.randomUUID().toString());
    for (int i = 0; i < count; i++) {
      var answer = routes.getAnswers(i);
      assertThat(answer.getMove()).isEqualTo(picks.get(i));
      assertThat(answer.hasRoute()).isTrue();
      batch.addMembers(
          SealedMove.newBuilder()
              .setOrdinal(i * 2)
              .setEffectId(v7())
              .setMove(answer.getMove())
              .setRoute(answer.getRoute()));
    }
    return seal(batch);
  }

  private RegionOwner owner(long count) {
    return first.toBuilder().setOwnerCount(count).setExecutorFence("opaque-" + count).build();
  }

  private static SettleRegionRequest empty(RegionOwner owner) {
    return SettleRegionRequest.newBuilder()
        .setInstalling(owner)
        .setNothingForWorld(Empty.getDefaultInstance())
        .build();
  }

  private static SettleRegionRequest takeover(RegionOwner owner, MoveBatch batch) {
    return empty(owner).toBuilder().setOpenBatch(batch).build();
  }

  private long receipts() {
    return sql.fetchSingle("SELECT count(*) FROM world_player_movement_receipt").get(0, Long.class);
  }

  private void firstUse() throws Exception {
    var b = batch(first, 0, 0, 1, "NORTH");
    assertThat(moves.apply(b).hasNotOwner()).isTrue();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var barrier = new CyclicBarrier(2);
      var a =
          pool.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return moves.settle(takeover(owner(8), b));
          });
      var c =
          pool.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return moves.settle(takeover(owner(9), b));
          });
      var newer = c.get(5, TimeUnit.SECONDS);
      var older = a.get(5, TimeUnit.SECONDS);
      assertThat(newer.getSettled().getAnswers(0).hasNever()).isTrue();
      assertThat(older.hasStaleOwner() || older.equals(newer)).isTrue();
      assertThat(moves.apply(b).getStored()).isEqualTo(newer.getSettled());
    }
    assertThat(moves.settle(empty(owner(9))).hasConflictingRequest()).isTrue();
    assertThat(moves.settle(empty(owner(10))).hasInstalledWithoutMoves()).isTrue();
    assertThat(moves.settle(empty(owner(10))).hasInstalledWithoutMoves()).isTrue();
    assertThat(moves.apply(b).getStored().getAnswers(0).hasNever()).isTrue();
    assertThat(receipts()).isZero();
  }

  private void allOrders() {
    // Three identical sends (including the late one), two distinct installers: 5!/3! orders.
    int sequence = 0;
    for (int a = 0; a < 5; a++)
      for (int b = 0; b < 5; b++) {
        if (a == b) continue;
        int index = sequence++;
        long before = receipts();
        var writer = owner(20 + index * 3);
        var next = owner(writer.getOwnerCount() + 1);
        var last = owner(writer.getOwnerCount() + 2);
        assertThat(moves.settle(empty(writer)).hasInstalledWithoutMoves()).isTrue();
        var batch = batch(writer, index + 1, 2 * index, 2, "NORTH");
        MoveBatchAnswers lasting = null;
        for (int step = 0; step < 5; step++) {
          MoveBatchAnswers answers;
          if (step == a || step == b) {
            var request = takeover(step == a ? next : last, batch);
            var response = moves.settle(request);
            if (step == a && b < a) {
              assertThat(response.hasStaleOwner()).isTrue();
              continue;
            }
            assertThat(moves.settle(request)).isEqualTo(response);
            answers = response.getSettled();
          } else {
            answers = moves.apply(batch).getStored();
          }
          assertThat(MoveBatchContract.answersMatch(batch, answers)).isTrue();
          if (lasting == null) lasting = answers;
          assertThat(answers).isEqualTo(lasting);
        }
        boolean applied = a != 0 && b != 0;
        assertThat(lasting.getAnswersList())
            .allMatch(answer -> applied ? answer.hasAppliedVersion() : answer.hasNever());
        assertThat(receipts() - before).isEqualTo(applied ? 2 : 0);
      }
    assertThat(sequence).isEqualTo(20);
  }

  private void concurrentSendAndSettle() throws Exception {
    var writer = owner(100);
    moves.settle(empty(writer));
    var batch = batch(writer, 100, 40, 2, "NORTH");
    var request = takeover(owner(102), batch);
    long before = receipts();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var barrier = new CyclicBarrier(2);
      var send =
          pool.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return moves.apply(batch);
          });
      var take =
          pool.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return moves.settle(request);
          });
      var answer = take.get(5, TimeUnit.SECONDS).getSettled();
      assertThat(send.get(5, TimeUnit.SECONDS).getStored()).isEqualTo(answer);
      assertThat(MoveBatchContract.answersMatch(batch, answer)).isTrue();
      assertThat(receipts() - before).isEqualTo(answer.getAnswers(0).hasNever() ? 0 : 2);
      var later = batch(owner(102), 105, 42, 1, "NORTH");
      assertThat(moves.apply(later).getStored().getAnswers(0).hasAppliedVersion()).isTrue();
      assertThat(moves.settle(request).getSettled()).isEqualTo(answer);
      assertThat(moves.apply(batch).getStored()).isEqualTo(answer);
      assertThat(moves.settle(takeover(owner(101), batch)).hasStaleOwner()).isTrue();
      assertThat(moves.settle(empty(owner(103))).hasInstalledWithoutMoves()).isTrue();
      assertThat(moves.apply(batch).hasNotOwner()).isTrue();
      assertThat(moves.apply(later).getStored().getAnswers(0).hasAppliedVersion()).isTrue();
      assertThat(moves.settle(takeover(owner(104), batch)).hasConflictingRequest()).isTrue();
    }
  }

  private void invalidAndMixed() {
    long before = receipts();
    var previous = batch(owner(103), 106, 43, 8, "NORTH");
    var epoch = owner(104).toBuilder().setRegionEpoch(2).build();
    assertThat(moves.settle(takeover(epoch, previous)).hasConflictingRequest()).isTrue();
    settleDuringLegacyDispatch(epoch);
    assertThat(moves.settle(empty(owner(105))).hasConflictingRequest()).isTrue();
    assertThat(moves.apply(previous).hasNotOwner()).isTrue();
    var b = batch(epoch, 0, 43, 8, "NORTH");
    var one = b.getMembers(0);
    var two = b.getMembers(1);
    for (var invalid :
        List.of(
            b.toBuilder().setMembers(0, two).setMembers(1, one).build(),
            b.toBuilder().removeMembers(1).build(),
            b.toBuilder().addMembers(two).build(),
            seal(
                b.toBuilder()
                    .setMembers(
                        1,
                        two.toBuilder()
                            .setMove(
                                two.getMove().toBuilder().setPlayer(one.getMove().getPlayer())))),
            seal(b.toBuilder().setMembers(1, two.toBuilder().setEffectId(one.getEffectId()))))) {
      assertThat(moves.apply(invalid).hasDigestConflict()).isTrue();
      assertThat(
              moves
                  .settle(
                      takeover(
                          epoch.toBuilder().setOwnerCount(106).setExecutorFence("later").build(),
                          invalid))
                  .hasConflictingRequest())
          .isTrue();
    }
    assertThat(receipts()).isEqualTo(before);
    var wrong =
        one.getMove().toBuilder()
            .setPlayer(
                one.getMove().getPlayer().toBuilder().setAccountId(UUID.randomUUID().toString()))
            .build();
    assertThat(moves.routes(read(epoch, 0, List.of(wrong))).getAnswers(0).hasRefusalReason())
        .isTrue();
    var otherRegion =
        epoch.toBuilder()
            .setRegion(epoch.getRegion().toBuilder().setRegionId(UUID.randomUUID().toString()))
            .build();
    assertThat(
            moves
                .routes(read(otherRegion, 0, List.of(one.getMove())))
                .getAnswers(0)
                .hasRefusalReason())
        .isTrue();
    var mixed = b.toBuilder();
    mixed.getMembersBuilder(1).getRouteBuilder().setFromLocationVersion(10);
    mixed.getMembersBuilder(2).getRouteBuilder().setExitId(north.getExitId() + 1);
    mixed.getMembersBuilder(3).getRouteBuilder().setLifecycleEpoch(north.getLifecycleEpoch() + 1);
    mixed.getMembersBuilder(4).getRouteBuilder().setFromRoomInstanceId(Long.MAX_VALUE);
    mixed.getMembersBuilder(5).getMoveBuilder().setDirection("SOUTH");
    mixed
        .getMembersBuilder(6)
        .getMoveBuilder()
        .getPlayerBuilder()
        .setRealmId(UUID.randomUUID().toString());
    mixed.getMembersBuilder(7).getRouteBuilder().setToRoomInstanceId(Long.MAX_VALUE);
    var sealed = seal(mixed);
    var stored = moves.apply(sealed).getStored();
    assertThat(MoveBatchContract.answersMatch(sealed, stored)).isTrue();
    assertThat(stored.getAnswers(0).getAppliedVersion()).isEqualTo(1);
    assertThat(stored.getAnswersList().subList(1, 8)).allMatch(a -> a.hasRefusedReason());
    assertThat(receipts()).isEqualTo(before + 1);
    assertThat(moves.apply(b).hasDigestConflict()).isTrue();
    assertThat(
            moves
                .apply(seal(b.toBuilder().setBatchId(UUID.randomUUID().toString())))
                .hasStaleTick())
        .isTrue();

    var actor = one.getMove().getPlayer();
    var scope =
        new Scope(
            UUID.fromString(actor.getTenantId()),
            instance,
            UUID.fromString(actor.getPlayableStateNamespaceId()),
            actor.getPlayableStateScope());
    var oldDigest = "sha256:" + "7".repeat(64);
    var region = UUID.fromString(first.getRegion().getRegionId());
    var oldRequest =
        new Move(
            new Actor(scope, UUID.fromString(actor.getCharacterId())),
            UUID.fromString(one.getEffectId()),
            oldDigest,
            region,
            2,
            104,
            new Location(north.getFromRoomInstanceId(), 0),
            north.getToRoomInstanceId());
    assertThat(legacy.readReceipt(oldRequest)).isEmpty();
    var receipt =
        sql.fetchSingle(
            "SELECT request_digest,executor_fence FROM world_player_movement_receipt WHERE"
                + " effect_id=?",
            UUID.fromString(one.getEffectId()));
    assertThat(receipt.get(0, String.class)).isEqualTo(sealed.getDigest());
    assertThat(receipt.get(1, Long.class)).isEqualTo(104);
    var exact =
        new Move(
            oldRequest.actor(),
            oldRequest.effectId(),
            sealed.getDigest(),
            region,
            2,
            104,
            oldRequest.from(),
            oldRequest.destinationRoomInstanceId());
    assertThatThrownBy(() -> legacy.commit(oldRequest)).isInstanceOf(IllegalStateException.class);
    var original = legacy.readReceipt(exact).orElseThrow();
    assertThat(legacy.commit(exact)).isEqualTo(original);
    assertThat(legacy.read(exact.actor())).contains(original.destination());

    // A duplicate receipt aborts the whole transaction, including its otherwise valid peer.
    var retry = batch(epoch, 1, 52, 2, "NORTH");
    var duplicate =
        seal(
            retry.toBuilder()
                .setMembers(1, retry.getMembers(1).toBuilder().setEffectId(one.getEffectId())));
    assertThatThrownBy(() -> moves.apply(duplicate)).isInstanceOf(DataAccessException.class);
    assertThat(receipts()).isEqualTo(before + 1);
    assertThat(moves.apply(retry).getStored().getAnswersList())
        .hasSize(2)
        .allMatch(a -> a.getAppliedVersion() == 1);
  }

  private void settleDuringLegacyDispatch(RegionOwner epoch) {
    var player = players.get(51).getPlayer();
    var request =
        CanonicalMovementDispatch.newBuilder()
            .setSchemaVersion(1)
            .setCommandId("delayed")
            .setCanonicalTenantUuid(player.getTenantId())
            .setCanonicalGameInstanceUuid(instance.toString())
            .setPlayableStateNamespaceUuid(player.getPlayableStateNamespaceId())
            .setPlayableStateScope(player.getPlayableStateScope())
            .setCharacterUuid(player.getCharacterId())
            .setOperationalRegionUuid(first.getRegion().getRegionId())
            .setEffectUuid(v7())
            .setRequestDigest("sha256:" + "7".repeat(64))
            .setRegionEpoch(1)
            .setExecutorFence(7)
            .setFromRoomInstanceId(north.getFromRoomInstanceId())
            .setFromLocationVersion(0)
            .setToRoomInstanceId(north.getToRoomInstanceId())
            .build();
    var scope =
        new Scope(
            UUID.fromString(player.getTenantId()),
            instance,
            UUID.fromString(player.getPlayableStateNamespaceId()),
            player.getPlayableStateScope());
    var actor = new Actor(scope, UUID.fromString(player.getCharacterId()));
    var source = new Location(north.getFromRoomInstanceId(), 0);
    assertThat(legacy.read(actor)).contains(source);
    long before = receipts();
    var dispatch = mock(CanonicalMovementDispatchClient.class);
    // Delay an affirmative answer from Game Session until the new owner has committed.
    doAnswer(
            invocation -> {
              assertThat(moves.settle(empty(epoch)).hasInstalledWithoutMoves()).isTrue();
              return null;
            })
        .when(dispatch)
        .requirePendingDispatch(request);
    var receiver =
        new CanonicalPlayerMovementGrpcService(
            "dev", legacy, mock(CanonicalInitialPlayerLocationService.class), dispatch);
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/dev/sa/game-session-service").orElseThrow();
    StreamObserver<CanonicalWorldMovementReceipt> reply = mock();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> receiver.commitMovement(request, reply));
    verify(dispatch).requirePendingDispatch(request);
    verify(reply)
        .onError(
            argThat(error -> Status.fromThrowable(error).getCode() == Status.Code.UNAVAILABLE));
    verifyNoMoreInteractions(reply);
    assertThat(legacy.read(actor)).contains(source);
    assertThat(receipts()).isEqualTo(before);
  }

  private void measure() {
    var owner = owner(105).toBuilder().setRegionEpoch(2).build();
    assertThat(moves.settle(empty(owner)).hasInstalledWithoutMoves()).isTrue();
    statements.set(0);
    var single = batch(owner, 2, 54, 1, "NORTH");
    int reads = statements.getAndSet(0);
    assertThat(moves.apply(single).getStored().getAnswers(0).getAppliedVersion()).isOne();
    int writes = statements.getAndSet(0);
    // Equal counts alone would let both batch sizes acquire the same expensive extra work.
    assertThat(reads).as("World route statements").isBetween(1, 4);
    assertThat(writes).as("World apply statements").isBetween(1, 12);
    var group = batch(owner, 3, 55, 200, "NORTH");
    assertThat(statements.getAndSet(0)).isEqualTo(reads);
    long start = System.nanoTime();
    var result = moves.apply(group);
    long elapsed = System.nanoTime() - start;
    assertThat(statements.get()).isEqualTo(writes);
    assertThat(result.getStored().getAnswersList())
        .hasSize(200)
        .allMatch(a -> a.getAppliedVersion() == 1);
    assertThat(moves.apply(group)).isEqualTo(result);
    for (int tick = 4; tick < 10; tick++) {
      var back = batch(owner, tick, 55, 200, tick % 2 == 0 ? "SOUTH" : "NORTH");
      assertThat(moves.apply(back).getStored().getAnswersList())
          .hasSize(200)
          .allMatch(a -> a.hasAppliedVersion());
    }
    var bytes =
        sql.fetchSingle(
            """
            SELECT round(avg(pg_column_size(r))), pg_total_relation_size('world_player_movement_receipt') / count(*), count(*)
            FROM world_player_movement_receipt r
            """);
    System.out.printf(
        "World 1 and 200: read %d, apply %d JDBC statements, 200 apply %.2f ms. Receipt %d"
            + " bytes/row, %d bytes/step including indexes (%d rows)%n",
        reads,
        writes,
        elapsed / 1e6,
        bytes.get(0, Long.class),
        bytes.get(1, Long.class),
        bytes.get(2, Long.class));
  }

  private void endedWorld() {
    var writer = owner(105).toBuilder().setRegionEpoch(2).build();
    var batch = batch(writer, 10, 255, 2, "NORTH");
    var later = batch(writer, 11, 257, 2, "NORTH");
    var saved = moves.apply(batch);
    assertThat(saved.getStored().getAnswersList()).hasSize(2).allMatch(a -> a.hasAppliedVersion());
    // Simulate an ended lifecycle in this test copy, outside movement's transactions.
    tx.executeWithoutResult(status -> {
      sql.execute("SET LOCAL session_replication_role=replica");
      sql.execute(
          "UPDATE world_instance SET status='TERMINATED', lifecycle_epoch=lifecycle_epoch+1,"
              + " row_version=row_version+1, terminated_at=CURRENT_TIMESTAMP");
    });
    assertThat(moves.apply(batch)).isEqualTo(saved);
    var install =
        takeover(writer.toBuilder().setOwnerCount(107).setExecutorFence("other").build(), batch);
    assertThat(moves.settle(install).getSettled()).isEqualTo(saved.getStored());
    var ended =
        seal(
            later.toBuilder()
                .setTurn(later.getTurn().toBuilder().setOwner(install.getInstalling())));
    assertThat(moves.apply(ended).getStored().getAnswersList())
        .hasSize(2)
        .allMatch(a -> a.hasRefusedReason());
    var registration = registry.current();
    registry.revoke(registration.revision(), registration.identity().digest());
    assertThat(moves.apply(batch)).isEqualTo(saved);
    assertThat(moves.settle(install).getSettled()).isEqualTo(saved.getStored());
  }

  private static final String RECEIPTS =
      """
      INSERT INTO world_player_movement_receipt
      SELECT canonical_tenant_id,canonical_game_instance_id,uuidv7(),playable_state_namespace_id,
        character_id,'sha256:'||repeat('a',64),?::uuid,1,7,runtime_room_instance_id,?,row_version,row_version+1
      FROM character_location
      """;

  private long timeGuard() {
    return tx.execute(status -> {
      status.setRollbackOnly();
      long start = System.nanoTime();
      assertThat(
              sql.execute(
                  RECEIPTS + " ORDER BY character_id LIMIT 200",
                  first.getRegion().getRegionId(),
                  north.getToRoomInstanceId()))
          .isEqualTo(200);
      assertThat(
              sql.execute(
                  """
                  UPDATE character_location l SET row_version=row_version+1, runtime_room_instance_id=r.to_room_instance_id
                  FROM world_player_movement_receipt r WHERE r.character_id=l.character_id
                  """))
          .isEqualTo(200);
      sql.execute("SET CONSTRAINTS ALL IMMEDIATE");
      return System.nanoTime() - start;
    });
  }

  private void guardColumns() {
    var columns =
        sql.fetch(
            """
            SELECT attname,atttypid::regtype::text FROM pg_attribute
            WHERE attrelid='character_location'::regclass AND attnum>0 AND NOT attisdropped
              AND attname NOT IN ('row_version','runtime_room_instance_id')
            ORDER BY attnum
            """);
    var body =
        sql.fetchSingle(
                "SELECT prosrc FROM pg_proc WHERE"
                    + " oid='world_guard_character_movement()'::regprocedure")
            .get(0, String.class);
    var protectedColumns = columns.getValues(0, String.class);
    assertThat(protectedColumns).hasSize(29).contains("initial_lifecycle_evidence_digest");
    for (String alias : List.of("NEW", "OLD")) {
      var references =
          java.util.regex.Pattern.compile(alias + "[.]([a-z_]+)")
              .matcher(body.substring(0, body.indexOf("OR NEW.row_version")))
              .results()
              .map(m -> m.group(1))
              .toList();
      assertThat(references).containsExactlyElementsOf(protectedColumns);
    }
    for (boolean created : List.of(false, true)) {
      var actor =
          sql.fetchSingle(
                  "SELECT character_id FROM character_location WHERE (entity_created_origin IS NOT"
                      + " NULL)=? LIMIT 1",
                  created)
              .get(0, UUID.class);
      for (var column : columns) {
        String name = column.get(0, String.class);
        String change =
            switch (column.get(1, String.class)) {
              case "uuid" -> "gen_random_uuid()";
              case "bigint" -> name + "+1";
              case "timestamp with time zone" -> name + " + interval '1 second'";
              case "jsonb" -> "jsonb_build_object('different',true)";
              default -> "'changed'";
            };
        assertThatThrownBy(() ->
                tx.executeWithoutResult(status -> {
                  sql.execute(
                      RECEIPTS + " WHERE character_id=?",
                      first.getRegion().getRegionId(),
                      north.getToRoomInstanceId(),
                      actor);
                  sql.execute(
                      "UPDATE character_location SET runtime_room_instance_id=?, row_version=1, "
                          + name
                          + "="
                          + change
                          + " WHERE character_id=?",
                      north.getToRoomInstanceId(),
                      actor);
                }))
            .as("%s protected for created=%s", name, created)
            .hasMessageContaining("exact movement receipt");
      }
    }
    var actor = UUID.fromString(players.getFirst().getPlayer().getCharacterId());
    assertThatThrownBy(() ->
            sql.execute(
                "UPDATE character_location SET runtime_room_instance_id=?, row_version=1 WHERE"
                    + " character_id=?",
                north.getToRoomInstanceId(),
                actor))
        .hasMessageContaining("exact movement receipt");
    assertThatThrownBy(() ->
            tx.executeWithoutResult(status -> {
              sql.execute(
                  RECEIPTS + " WHERE character_id=?",
                  first.getRegion().getRegionId(),
                  north.getToRoomInstanceId(),
                  actor);
              sql.execute(
                  "UPDATE character_location SET runtime_room_instance_id=?,row_version=2 WHERE"
                      + " character_id=?",
                  north.getToRoomInstanceId(),
                  actor);
            }))
        .hasMessageContaining("exact movement receipt");
    assertThatThrownBy(() ->
            tx.executeWithoutResult(status -> {
              sql.execute(
                  RECEIPTS + " WHERE character_id=?",
                  first.getRegion().getRegionId(),
                  north.getToRoomInstanceId(),
                  actor);
              sql.execute("SET CONSTRAINTS ALL IMMEDIATE");
            }))
        .hasMessageContaining("requires its committed destination");
    assertThat(receipts()).isZero();
  }
}
